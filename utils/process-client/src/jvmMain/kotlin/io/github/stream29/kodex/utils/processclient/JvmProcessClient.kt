@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual class PlatformProcessClient actual constructor(
    scope: CoroutineScope,
) :
    CoroutineScope by scope,
    ProcessClient {

    actual override suspend fun start(command: ProcessCommand): ProcessSession =
        this@PlatformProcessClient.acquireProcessSession(Dispatchers.IO) {
            this@PlatformProcessClient.requireOpen()
            command.startJvmProcess(this@PlatformProcessClient)
        }

    actual override fun close() {
        cancel()
    }
}

private fun ProcessCommand.startJvmProcess(ownerScope: CoroutineScope): ProcessSession {
    val builder = ProcessBuilder(
        buildList(arguments.size + 1) {
            add(executable)
            addAll(arguments)
        },
    )
    val workdir = workingDirectory.toString()
    if (workdir != ".") {
        builder.directory(File(workdir))
    }
    if (environment.isNotEmpty()) {
        builder.environment().putAll(environment)
    }
    val process = try {
        builder.start()
    } catch (failure: Throwable) {
        throw ProcessException("Failed to start process with $executable.", failure)
    }
    return JvmProcessSession(process, ownerScope)
}

private class JvmProcessSession(
    private val process: Process,
    ownerScope: CoroutineScope,
) : ProcessSession {
    private val processStdin = JvmProcessOutputSink(process.outputStream)
    private val processStdout = JvmProcessInputSource(process.inputStream)
    private val processStderr = JvmProcessInputSource(process.errorStream)

    override val stdin: CoroutineRawSink = processStdin
    override val stdout: CoroutineRawSource = processStdout
    override val stderr: CoroutineRawSource = processStderr
    private val exitCodeDeferred = CompletableDeferred<Int>()
    override val exitCode: Deferred<Int> = exitCodeDeferred
    private val closeRequested = CompletableDeferred<Unit>()
    private val releaseResult = CompletableDeferred<Result<Unit>>()

    // Owned child ensures parent cancellation or closeAndJoin waits for termination,
    // pump completion, and exit observation before returning.
    private val lifecycle = ownerScope.launch(start = CoroutineStart.ATOMIC) {
        val stdoutPump = launch(Dispatchers.IO) { processStdout.pump() }
        val stderrPump = launch(Dispatchers.IO) { processStderr.pump() }
        launch { publishExit() }
        try {
            closeRequested.await()
        } finally {
            close()
            withContext(NonCancellable + Dispatchers.IO) {
                terminateProcessTree(process)
                publishExit()
                var cleanup: Throwable? = null
                suspend fun release(action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (failure: Throwable) {
                        val first = cleanup
                        if (first == null) cleanup = failure
                        else if (first !== failure) first.addSuppressed(failure)
                    }
                }
                release { processStdin.close() }
                release { processStdout.close() }
                release { processStderr.close() }
                stdoutPump.cancel()
                stderrPump.cancel()
                release { stdoutPump.join() }
                release { stderrPump.join() }
                releaseResult.complete(cleanup?.let { Result.failure(it) } ?: Result.success(Unit))
            }
        }
    }

    override fun close() {
        processStdin.requestClose()
        processStdout.requestClose()
        processStderr.requestClose()
        closeRequested.complete(Unit)
    }

    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close()
        lifecycle.join()
        releaseResult.await().getOrThrow()
    }

    private suspend fun publishExit() {
        if (exitCodeDeferred.isCompleted) return
        try {
            exitCodeDeferred.complete(awaitProcessExit(process))
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            exitCodeDeferred.completeExceptionally(failure)
        }
    }
}

private class JvmProcessInputSource(
    private val inputStream: InputStream,
) : CoroutineRawSource {
    private val stateLock = Any()
    private val readMutex = Mutex()
    private val buffered = Buffer()
    private val streamClosed = AtomicBoolean(false)
    private var eof = false
    private var closed = false
    private var readFailure: Throwable? = null
    private var dataWaiter: CompletableDeferred<Unit>? = null
    private var spaceWaiter: CompletableDeferred<Unit>? = null

    suspend fun pump() {
        val chunk = ByteArray(ProcessStreamChunkSize)
        try {
            while (!isClosed()) {
                awaitSpaceIfFull()
                if (isClosed()) break
                val read = inputStream.read(chunk)
                if (read < 0) {
                    markEof()
                    break
                }
                if (read > 0) {
                    appendBytes(chunk, read)
                }
            }
        } catch (failure: CancellationException) {
            markClosed()
            throw failure
        } catch (failure: Throwable) {
            if (isClosed()) {
                markEof()
            } else {
                markFailure(
                    failure as? IOException
                        ?: IOException(failure.message ?: "Process stream read failed.", failure),
                )
            }
        } finally {
            closeUnderlyingStream()
            wakeAll()
        }
    }

    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount: $byteCount" }
        if (byteCount == 0L) {
            if (isClosed()) throw IOException("Process stream is closed.")
            return 0L
        }
        return readMutex.withLock {
            var readCount: Long? = null
            while (readCount == null) {
                var waiter: CompletableDeferred<Unit>? = null
                synchronized(stateLock) {
                    if (closed) throw IOException("Process stream is closed.")
                    if (buffered.size > 0L) {
                        val toRead = minOf(buffered.size, byteCount)
                        val read = buffered.readAtMostTo(sink, toRead)
                        if (buffered.size < MaxBufferedBytes) {
                            spaceWaiter?.complete(Unit)
                            spaceWaiter = null
                        }
                        readCount = read
                    } else if (eof) {
                        readFailure?.let { throw it }
                        readCount = -1L
                    } else {
                        val existing = dataWaiter
                        waiter = if (existing != null && !existing.isCompleted) {
                            existing
                        } else {
                            CompletableDeferred<Unit>().also { dataWaiter = it }
                        }
                    }
                }
                waiter?.await()
            }
            readCount
        }
    }

    fun requestClose() {
        markClosed()
    }

    override suspend fun close() {
        markClosed()
        withContext(NonCancellable + Dispatchers.IO) {
            closeUnderlyingStream()
        }
    }

    private fun isClosed(): Boolean = synchronized(stateLock) { closed }

    private suspend fun awaitSpaceIfFull() {
        while (true) {
            val waiter = synchronized(stateLock) {
                if (closed || buffered.size < MaxBufferedBytes) return
                val existing = spaceWaiter
                if (existing != null && !existing.isCompleted) {
                    existing
                } else {
                    CompletableDeferred<Unit>().also { spaceWaiter = it }
                }
            }
            waiter.await()
        }
    }

    private fun appendBytes(chunk: ByteArray, count: Int) {
        synchronized(stateLock) {
            if (closed) return
            buffered.write(chunk, 0, count)
            dataWaiter?.complete(Unit)
            dataWaiter = null
        }
    }

    private fun markEof() {
        synchronized(stateLock) {
            eof = true
            dataWaiter?.complete(Unit)
            dataWaiter = null
        }
    }

    private fun markFailure(failure: Throwable) {
        synchronized(stateLock) {
            if (readFailure == null) readFailure = failure
            eof = true
            dataWaiter?.complete(Unit)
            dataWaiter = null
        }
    }

    private fun markClosed() {
        synchronized(stateLock) {
            closed = true
            buffered.clear()
            dataWaiter?.complete(Unit)
            dataWaiter = null
            spaceWaiter?.complete(Unit)
            spaceWaiter = null
        }
    }

    private fun wakeAll() {
        synchronized(stateLock) {
            dataWaiter?.complete(Unit)
            dataWaiter = null
            spaceWaiter?.complete(Unit)
            spaceWaiter = null
        }
    }

    private fun closeUnderlyingStream() {
        if (streamClosed.compareAndSet(false, true)) {
            runCatching { inputStream.close() }
        }
    }
}

private class JvmProcessOutputSink(
    private val outputStream: OutputStream,
) : CoroutineRawSink {
    private val closed = AtomicBoolean(false)
    private val streamClosed = AtomicBoolean(false)

    override suspend fun write(source: Buffer, byteCount: Long) {
        require(byteCount >= 0L) { "byteCount: $byteCount" }
        if (closed.get()) throw IOException("Process standard input is closed.")
        if (byteCount == 0L) return
        var remaining = byteCount
        while (remaining > 0L) {
            currentCoroutineContext().ensureActive()
            if (closed.get()) throw IOException("Process standard input is closed.")
            val chunkLength = minOf(remaining, ProcessStreamChunkSize.toLong()).toInt()
            val chunk = source.readByteArray(chunkLength)
            withContext(Dispatchers.IO) {
                try {
                    outputStream.write(chunk)
                    outputStream.flush()
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw failure
                }
            }
            remaining -= chunkLength
        }
    }

    override suspend fun flush() {
        if (closed.get()) throw IOException("Process standard input is closed.")
        withContext(Dispatchers.IO) {
            try {
                outputStream.flush()
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                throw failure
            }
        }
    }

    fun requestClose() {
        closed.set(true)
    }

    override suspend fun close() {
        closed.set(true)
        if (streamClosed.compareAndSet(false, true)) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { outputStream.close() }
            }
        }
    }
}

private fun terminateProcessTree(process: Process) {
    if (!process.isAlive) return
    try {
        // A newly started shell can fork between descendants() and destroyForcibly().
        // A missed child keeps both pipes open and blocks the JDK's process reaper.
        if (System.getProperty("os.name") == "Linux") {
            runCatching {
                val stop = ProcessBuilder("/bin/kill", "-STOP", process.pid().toString()).start()
                if (stop.waitFor() == 0) {
                    val status = File("/proc/${process.pid()}/status")
                    // If the process is stuck in kernel I/O, still proceed to SIGKILL.
                    val deadline = System.nanoTime() + 250_000_000L
                    while (process.isAlive && System.nanoTime() - deadline < 0L) {
                        val state = status.useLines { lines -> lines.first { it.startsWith("State:") } }
                        if (state.startsWith("State:\tT") || state.startsWith("State:\tZ")) break
                        Thread.sleep(1)
                    }
                }
            }
        }
        val descendants = runCatching {
            process.descendants().use { stream -> stream.toList() }
        }.getOrDefault(emptyList())
        for (descendant in descendants.asReversed()) {
            runCatching { descendant.destroyForcibly() }
        }
    } finally {
        runCatching { process.destroyForcibly() }
    }
}

private suspend fun awaitProcessExit(process: Process): Int =
    suspendCancellableCoroutine { continuation ->
        process.onExit().whenComplete { completed, error ->
            if (!continuation.isActive) return@whenComplete
            if (error != null) {
                continuation.resumeWithException(
                    ProcessException("Failed to observe process exit.", error),
                )
            } else {
                continuation.resume(completed.exitValue())
            }
        }
    }

private const val ProcessStreamChunkSize: Int = 8_192
private const val MaxBufferedBytes: Long = 64L * 1024L
