package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.NativeReadyProcessStream
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal suspend fun CoroutineScope.startPipeProcess(
    client: ProcessClient,
    command: RawProcessCommand,
    markers: ShellMarkers?,
): ProcessSession {
    val process = client.start(
        ProcessCommand(
            executable = command.executable,
            arguments = command.argv,
            workingDirectory = command.workingDirectory,
            environment = command.environment,
        ),
    )
    return PipeProcessSession(process, this, markers)
}

@OptIn(ExperimentalAtomicApi::class)
internal class ProcessStdinWriter(
    private val scope: CoroutineScope,
    private val sessionJob: Job,
    private val writeContext: CoroutineContext = EmptyCoroutineContext,
    private val writeChunk: suspend (String) -> Unit,
    private val onCloseSink: suspend () -> Unit = {},
    private val onWriteFailure: (Throwable) -> Unit,
) {
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val sinkClosed = AtomicBoolean(false)
    private val abortCause = AtomicReference<Throwable?>(null)
    private val activeJob = AtomicReference<Job?>(null)
    private var lingeringJob: Job? = null

    suspend fun write(text: String) {
        abortCause.load()?.let { throw it }
        if (closed.load()) throw ProcessStdinClosedException()
        sessionJob.ensureActive()
        mutex.withLock {
            abortCause.load()?.let { throw it }
            if (closed.load()) throw ProcessStdinClosedException()
            sessionJob.ensureActive()
            lingeringJob?.let { previous ->
                if (!previous.isCompleted) previous.join()
                lingeringJob = null
                abortCause.load()?.let { throw it }
                if (closed.load()) throw ProcessStdinClosedException()
                sessionJob.ensureActive()
            }
            if (text.isEmpty()) return@withLock
            val job = scope.async(context = writeContext, start = CoroutineStart.LAZY) {
                writeChunk(text)
            }
            activeJob.store(job)
            try {
                abortCause.load()?.let { cause ->
                    job.cancel(cause.asStdinCancellation())
                    throw cause
                }
                if (closed.load()) {
                    job.cancel(CancellationException("Process standard input is closed."))
                    throw ProcessStdinClosedException()
                }
                job.await()
            } catch (cancelled: CancellationException) {
                job.cancel(cancelled)
                currentCoroutineContext().ensureActive()
                abortCause.load()?.let { throw it }
                if (closed.load()) throw ProcessStdinClosedException()
                throw cancelled
            } catch (failure: Throwable) {
                abortCause.load()?.let { throw it }
                onWriteFailure(failure)
                throw failure
            } finally {
                activeJob.compareAndSet(job, null)
                if (job.isActive) job.cancel()
                if (!job.isCompleted) lingeringJob = job
            }
        }
    }

    suspend fun close() {
        closed.store(true)
        mutex.withLock { closeSinkOnce() }
    }

    fun markClosed() {
        closed.store(true)
    }

    suspend fun closeSinkOnce() {
        if (!sinkClosed.compareAndSet(expectedValue = false, newValue = true)) return
        onCloseSink()
    }

    fun abort(cause: Throwable) {
        abortCause.compareAndSet(null, cause)
        closed.store(true)
        activeJob.load()?.cancel(cause.asStdinCancellation())
    }
}

private fun Throwable.asStdinCancellation(): CancellationException =
    this as? CancellationException ?: CancellationException(message ?: "Process standard input was aborted.", this)

@OptIn(ExperimentalAtomicApi::class, NativeProcessAdapterApi::class)
internal class PipeProcessSession(
    private val process: io.github.stream29.kodex.utils.processclient.ProcessSession,
    parentScope: CoroutineScope,
    private val markers: ShellMarkers? = null,
) : ProcessSession {
    private val sessionJob: CompletableJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + sessionJob)
    override val stdout: StdoutBuffer
        field = MutableStdoutBuffer(scope)
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    private val terminationRequested: CompletableDeferred<Unit> = CompletableDeferred()
    private val outputEofCount = AtomicInt(0)
    private var primaryFailure: Throwable? = null

    private val stdinWriter = ProcessStdinWriter(
        scope = scope,
        sessionJob = sessionJob,
        writeChunk = ::writeStdinChunk,
        onCloseSink = ::closeProcessStdin,
        onWriteFailure = ::handleStdinWriteFailure,
    )

    private val cancellationGuard: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } catch (failure: CancellationException) {
            if (primaryFailure == null && !exitCode.isCompleted) {
                // Read the cancellation admitted by the actual session Job,
                // not its debug-recovered copy thrown by awaitCancellation.
                @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
                val admitted = sessionJob.getCancellationException()
                primaryFailure = admitted
            }
            throw failure
        } finally {
            releaseAfterSessionEnd()
        }
    }

    private val outputReaders: List<Job> = listOf(
        scope.launch {
            readOutput(process.stdout, stderr = false)
        },
        scope.launch {
            readOutput(process.stderr, stderr = true)
        },
    )

    init {
        scope.launch {
            try {
                val code = process.exitCode.await()
                outputReaders.joinAll()
                complete(code)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                fail(failure)
            }
        }
    }

    override suspend fun writeStdin(text: String) {
        stdinWriter.write(text)
    }

    override suspend fun closeStdin() {
        stdinWriter.close()
    }

    override fun close() {
        if (exitCode.isCompleted || !terminationRequested.complete(Unit)) return
        val cancellation = processCancellation()
        stdinWriter.abort(cancellation)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                process.closeAndJoin()
                runCatching { stdinWriter.closeSinkOnce() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                fail(failure)
            }
        }
    }

    private suspend fun emitOutput(bytes: ByteArray, stderr: Boolean) {
        if (bytes.isEmpty()) return
        sessionJob.ensureActive()
        if (markers == null) {
            stdout.append(bytes)
        } else {
            markers.emit(bytes, stdout, stderr = stderr)
        }
    }

    private suspend fun complete(code: Int) {
        markers?.finish()
        stdinWriter.markClosed()
        if (!exitCode.complete(code)) return
        stdout.signalTerminal()

        scope.launch {
            if (outputEofCount.load() == outputReaders.size && !terminationRequested.isCompleted) {
                // The reactor detaches completed writes before dispatching their
                // results. Retire only pending I/O; cancelling the writer here
                // would also discard a success already consumed by the child.
                val input = process.stdin
                if (input is NativeReadyProcessStream) input.requestClose()
                else stdinWriter.abort(ProcessStdinClosedException())
            }
            stdinWriter.close()
            cancellationGuard.cancel()
            cancellationGuard.join()
            sessionJob.complete()
        }
    }

    private fun fail(failure: Throwable) {
        if (exitCode.completeExceptionally(failure)) {
            primaryFailure = failure
            sessionJob.cancel(processCancellation(failure))
        }
    }

    private suspend fun writeStdinChunk(text: String) {
        val input = Buffer().apply { write(text.encodeToByteArray()) }
        val sink = process.stdin
        sink.write(input, input.size)
        // Readiness-based descriptors write directly; their flush only checks
        // whether a concurrent exit has already retired the descriptor.
        if (sink !is NativeReadyProcessStream) sink.flush()
    }

    private suspend fun closeProcessStdin() {
        try {
            process.stdin.close()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            if (!terminationRequested.isCompleted && !exitCode.isCompleted) fail(failure)
        }
    }

    private fun handleStdinWriteFailure(failure: Throwable) {
        if (!terminationRequested.isCompleted && !process.exitCode.isCompleted) {
            if (failure is IOException) {
                stdinWriter.abort(failure)
            } else {
                fail(failure)
            }
        }
    }

    private suspend fun readOutput(
        source: CoroutineRawSource,
        stderr: Boolean,
    ) {
        try {
            val output = Buffer()
            while (true) {
                val count = source.readAtMostTo(output, ProcessIoChunkSize)
                if (count < 0L) {
                    outputEofCount.fetchAndAdd(1)
                    break
                }
                if (count > 0L) emitOutput(output.readByteArray(count.toInt()), stderr)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: IOException) {
            if (!terminationRequested.isCompleted && !process.exitCode.isCompleted) {
                fail(ProcessException("Failed to read process output.", failure))
            }
        } catch (failure: Throwable) {
            if (!terminationRequested.isCompleted) fail(failure)
        }
    }

    private suspend fun releaseAfterSessionEnd() {
        withContext(NonCancellable) {
            if (primaryFailure == null && exitCode.isCompleted && exitCode.isCancelled) {
                // Deferred completion can wake a cancelling consumer before
                // fail() has published primaryFailure on this worker.
                runCatching { exitCode.await() }.exceptionOrNull()?.let { primaryFailure = it }
            }
            if (!exitCode.isCompleted || exitCode.isCancelled) {
                val cancellation = primaryFailure as? CancellationException ?: processCancellation()
                exitCode.completeExceptionally(cancellation)
                stdinWriter.abort(cancellation)
                stdout.abort(cancellation)
            }
            try {
                process.closeAndJoin()
            } catch (cleanupFailure: Throwable) {
                val primary = primaryFailure
                if (primary != null) {
                    if (cleanupFailure !== primary) primary.addSuppressed(cleanupFailure)
                } else {
                    throw cleanupFailure
                }
            } finally {
                runCatching { stdinWriter.closeSinkOnce() }
            }
        }
    }

    private fun processCancellation(cause: Throwable? = null): CancellationException =
        CancellationException(cause?.message ?: "Process session is closed.")
}

private const val ProcessIoChunkSize: Long = 8_192L
