@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, NativeProcessAdapterApi::class)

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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Blocking pipes must not exhaust the default IO permits needed to terminate them.
internal val processIo = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.ProcessIO")

@NativeProcessAdapterApi
public actual suspend fun startPlatformPipe(
    owner: CoroutineScope,
    prefix: ProcessCommand,
    operand: String?,
): ProcessSession {
    if (operand != null) require('\u0000' !in operand) { "Process operand must not contain NUL." }
    val observation = currentCoroutineContext()[ProcessStartObservation]
    return owner.acquireProcessSession(processIo, observation) {
        owner.requireOpen()
        prefix.startJvmProcess(owner, operand, observation)
    }
}

internal fun ProcessCommand.toProcessBuilder(operand: String? = null): ProcessBuilder {
    val builder = if (operand == null) {
        ProcessBuilder(
            buildList(arguments.size + 1) {
                add(executable)
                addAll(arguments)
            },
        )
    } else {
        ProcessBuilder(executable, *arguments.toTypedArray(), operand)
    }
    val workdir = workingDirectory.toString()
    if (workdir != ".") {
        builder.directory(File(workdir))
    }
    if (environment.isNotEmpty()) {
        builder.environment().putAll(environment)
    }
    return builder
}

private suspend fun ProcessCommand.startJvmProcess(
    ownerScope: CoroutineScope,
    operand: String?,
    observation: ProcessStartObservation?,
): ProcessSession {
    val builder = toProcessBuilder(operand)
    val process = try {
        builder.start().also { observation?.markMayStillRun() }
    } catch (failure: Throwable) {
        throw ProcessException("Failed to start process with $executable.", failure)
    }
    return try {
        JvmProcessSession(process, ownerScope, observation)
    } catch (failure: Throwable) {
        // The lifecycle is installed last. Until then the starter owns all pipes.
        throw withContext(NonCancellable) {
            val cleanup = ProcessCleanup()
            cleanup.attemptObserved(observation, "jvm.rollbackTerminate") { terminateProcessTree(process) }
            cleanup.attemptObserved(observation, "jvm.rollbackCloseStdin") { process.outputStream.close() }
            cleanup.attemptObserved(observation, "jvm.rollbackCloseStdout") { process.inputStream.close() }
            cleanup.attemptObserved(observation, "jvm.rollbackCloseStderr") { process.errorStream.close() }
            cleanup.attemptObserved(observation, "jvm.rollbackAwaitExit") {
                awaitProcessExit(process)
                observation?.confirmExited()
            }
            finalizeRollbackFailure(
                primary = failure,
                cleanupFailure = cleanup.failure,
                unconfirmed = cleanup.failure != null,
                unconfirmedMessage = "JVM process termination, pipe close, or exit wait could not be confirmed.",
            )
        }
    }
}

private class JvmProcessSession(
    private val process: Process,
    ownerScope: CoroutineScope,
    private val observation: ProcessStartObservation?,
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

    // Joining this child also waits for both pumps, unlike observing exitCode.
    private val lifecycle = ownerScope.launch(processIo, start = CoroutineStart.ATOMIC) {
        val lifecycleJob = coroutineContext.job
        val cleanup = ProcessCleanup()
        try {
            launch { processStdout.pump() }
            launch { processStderr.pump() }
            launch { publishExit() }
            closeRequested.await()
        } catch (failure: Throwable) {
            if (failure !is CancellationException || lifecycleJob.isActive) cleanup.record(failure)
        } finally {
            withContext(NonCancellable) {
                cleanup.attemptObserved(observation, "jvm.closeRequest") { close() }
                // A concurrent writer or closer may be waiting for the child to die.
                cleanup.attemptObserved(observation, "jvm.terminate") { terminateProcessTree(process) }
                cleanup.attemptObserved(observation, "jvm.publishExit") { publishExit() }
                cleanup.attemptObserved(observation, "jvm.closeStdin") { processStdin.close() }
                cleanup.attemptObserved(observation, "jvm.closeStdout") { processStdout.close() }
                cleanup.attemptObserved(observation, "jvm.closeStderr") { processStderr.close() }
                cleanup.attemptObserved(observation, "jvm.cancelChildren") { lifecycleJob.cancelChildren() }
                releaseResult.complete(cleanup.result())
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
            val code = awaitProcessExit(process)
            observation?.confirmExited()
            exitCodeDeferred.complete(code)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            observation?.recordFailure("jvm.exitAwait", failure)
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
    private val closeDone = AtomicReference<CompletableDeferred<Unit>?>()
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
            try {
                closeUnderlyingStream(inputStream, closeDone)
            } finally {
                wakeAll()
            }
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
        closeUnderlyingStream(inputStream, closeDone)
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

}

private class JvmProcessOutputSink(
    private val outputStream: OutputStream,
) : CoroutineRawSink {
    private val closed = AtomicBoolean(false)
    private val closeDone = AtomicReference<CompletableDeferred<Unit>?>()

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
            withContext(processIo) {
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
        withContext(processIo) {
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
        closeUnderlyingStream(outputStream, closeDone)
    }
}

private suspend fun closeUnderlyingStream(
    stream: Closeable,
    closeDone: AtomicReference<CompletableDeferred<Unit>?>,
) {
    withContext(NonCancellable + processIo) {
        val done = CompletableDeferred<Unit>()
        val pending = closeDone.compareAndExchange(null, done)
        if (pending != null) return@withContext pending.await()
        try {
            runCatching { stream.close() }
        } finally {
            // A best-effort JDK close has finished, not merely been claimed.
            done.complete(Unit)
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

internal suspend fun awaitProcessExit(process: Process): Int =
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
