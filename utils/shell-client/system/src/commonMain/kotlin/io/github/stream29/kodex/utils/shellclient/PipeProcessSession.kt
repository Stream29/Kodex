@file:OptIn(io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessSession
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownDecision
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.NativeReadyProcessStream
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession as RawSession
import io.github.stream29.kodex.utils.processclient.ProcessStartObservation
import io.github.stream29.kodex.utils.processclient.startPlatformPipe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal suspend fun PlatformShellClient.startPipes(
    prefix: RawProcessCommand,
    operand: String?,
): RawSession = startPlatformPipe(
    owner = this,
    prefix = ProcessCommand(
        executable = prefix.executable,
        arguments = prefix.argv,
        workingDirectory = prefix.workingDirectory,
        environment = prefix.environment,
    ),
    operand = operand,
)

@OptIn(ManagedShellSessionApi::class)
internal suspend fun startPipeProcess(
    client: PlatformShellClient,
    command: RawProcessCommand,
    operand: String?,
    awaitHandoff: suspend () -> Unit,
    sessionScope: CoroutineScope,
    sessionJob: CompletableJob,
    scriptObservation: ShellScriptObservation? = null,
): StartedShellSession {
    val pipeObservation = scriptObservation?.let { observation ->
        ProcessStartObservation().also(observation::attachPipeObservation)
    }
    var unhandedProcess: RawSession? = null
    val process = try {
        if (pipeObservation != null) {
            withContext(pipeObservation) {
                client.startPipes(command, operand).also { unhandedProcess = it }
            }
        } else {
            client.startPipes(command, operand)
        }
    } catch (failure: Throwable) {
        val raw = unhandedProcess ?: throw failure
        throw rollbackUnwrappedPipe(raw, failure, scriptObservation, "unhanded")
    }
    val session = try {
        PipeProcessSession(process, sessionScope, sessionJob, command.requireOutputAck, scriptObservation)
    } catch (failure: Throwable) {
        throw rollbackUnwrappedPipe(process, failure, scriptObservation, "constructor")
    }
    // Construction installed the sole release guard. Never close raw directly again.
    try {
        val result = if (process is NativeManagedProcessSession) ManagedPipeSession(session, process) else session
        session.observe {
            awaitHandoff()
            scriptObservation?.handoff?.await()
        }
        return result
    } catch (failure: Throwable) {
        throw withContext(NonCancellable) {
            val cleanup = ProcessCleanup()
            if (process is NativeManagedProcessSession) cleanup.attempt { process.claimTermination() }
            cleanup.rollback(session, joinSession = false)
            cleanup.failure?.let {
                scriptObservation?.recordFailure("pipe.observeRollback", it)
            }
            finalizePipeRollback(failure, cleanup.failure)
        }
    }
}

// Before the session guard takes over, this caller owns both release and exit observation.
private suspend fun rollbackUnwrappedPipe(
    raw: RawSession,
    primary: Throwable,
    observation: ShellScriptObservation?,
    phase: String,
): Throwable = withContext(NonCancellable) {
    val closeFailure = runCatching { raw.closeAndJoin() }.exceptionOrNull()
    val exit = raw.exitCode
    val exitFailure = if (exit.isCompleted) {
        exit.completedFailure().also { if (it == null) observation?.confirmExited() }
    } else null
    closeFailure?.let { observation?.recordFailure("pipe.${phase}CloseAndJoin", it) }
    exitFailure?.let { observation?.recordFailure("pipe.${phase}Exit", it) }
    finalizePipeRollback(primary, closeFailure, exitFailure)
}

private fun finalizePipeRollback(primary: Throwable, vararg failures: Throwable?): Throwable {
    if (failures.all { it == null || it === primary }) return primary
    val result = if (primary is CancellationException) {
        CancellationException(primary.message ?: "Shell pipe acquisition cancelled.", primary)
    } else primary
    val cleanup = ProcessCleanup(result)
    for (failure in failures) if (failure != null && failure !== primary) cleanup.record(failure)
    return result
}

@OptIn(ManagedShellSessionApi::class)
private class ManagedPipeSession(
    session: StartedShellSession,
    private val raw: NativeManagedProcessSession,
) : StartedShellSession by session, ManagedShellSession, NativeManagedProcessHandle by raw {
    override fun requestTerminate(): Boolean = raw.claimTermination()

    override suspend fun awaitRelease() {
        cleanupJob.join()
        releaseFailure?.let { throw it }
        raw.awaitRelease().getOrThrow()
    }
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

@OptIn(ExperimentalAtomicApi::class, ManagedShellSessionApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private class PipeProcessSession(
    private val process: io.github.stream29.kodex.utils.processclient.ProcessSession,
    sessionScope: CoroutineScope,
    private val sessionJob: CompletableJob,
    requireOutputAck: Boolean,
    private val scriptObservation: ShellScriptObservation?,
) : StartedShellSession {
    override val scope: CoroutineScope = sessionScope
    override val stdout: StdoutBuffer
        field = MutableStdoutBuffer(scope, requireOutputAck = requireOutputAck)
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    private val managed = process as? NativeManagedProcessSession
    private val terminationRequested: CompletableDeferred<Unit> = CompletableDeferred()
    private val outputEofCount = AtomicInt(0)
    private val readerFailure = AtomicReference<Throwable?>(null)
    override val cleanup = ProcessCleanup()
    @Volatile
    override var releaseFailure: Throwable? = null
        private set
    override val rawExitFailure get() = process.exitCode.completedFailure()

    private val stdinWriter = ProcessStdinWriter(
        scope = scope,
        sessionJob = sessionJob,
        writeChunk = ::writeStdinChunk,
        onCloseSink = ::closeProcessStdin,
        onWriteFailure = ::handleStdinWriteFailure,
    )

    // Last construction step: from here on this guard owns the raw session.
    override val cleanupJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            releaseAfterSessionEnd()
        }
    }

    private sealed interface ObserveOutcome {
        data class Drained(val code: Int, val readerCount: Int) : ObserveOutcome
        data class Abnormal(val decision: NativeProcessTeardownDecision) : ObserveOutcome
    }

    fun observe(awaitHandoff: suspend () -> Unit) {
        val outputReaders = listOf(
            scope.launch { readOutput(process.stdout) },
            scope.launch { readOutput(process.stderr) },
        )
        scope.launch {
            val observerJob = currentCoroutineContext().job
            try {
                val managedProcess = managed
                if (managedProcess == null) {
                    val code = process.exitCode.await()
                    outputReaders.joinAll()
                    awaitHandoff()
                    complete(code)
                    return@launch
                }
                val outcome = coroutineScope {
                        val naturalDrain = async {
                            val code = process.exitCode.await()
                            outputReaders.joinAll()
                            ObserveOutcome.Drained(code, outputReaders.size)
                        }
                        try {
                            select<ObserveOutcome> {
                                naturalDrain.onAwait { it }
                                managedProcess.abnormalDecision.onAwait { ObserveOutcome.Abnormal(it) }
                            }
                        } finally {
                            naturalDrain.cancel()
                        }
                }

                when (outcome) {
                    is ObserveOutcome.Drained -> {
                        val readerErr = readerFailure.load()
                        if (readerErr != null) {
                            fail(readerErr)
                            return@launch
                        }
                        if (terminationRequested.isCompleted) {
                            finishAfterTermination(outputReaders)
                            return@launch
                        }
                        if (outputEofCount.load() != outcome.readerCount || outputReaders.any { it.isCancelled }) {
                            fail(ProcessException("Process output did not reach EOF."))
                            return@launch
                        }
                        awaitHandoff()
                        if (terminationRequested.isCompleted) {
                            finishAfterTermination(outputReaders)
                            return@launch
                        }
                        val preSealRejection = managedProcess.checkDeliverable()
                        if (preSealRejection != null) {
                            if (preSealRejection.reason != null) fail(checkNotNull(preSealRejection.reason))
                            else finishAfterTermination(outputReaders)
                            return@launch
                        }
                        stdinWriter.markClosed()
                        // The reactor detaches completed writes before dispatching their
                        // results. Retire only pending I/O; cancelling the writer here
                        // would also discard a success already consumed by the child.
                        val input = process.stdin
                        if (input is NativeReadyProcessStream) input.requestClose()
                        else stdinWriter.abort(ProcessStdinClosedException())
                        stdinWriter.close()
                        managedProcess.requestNaturalRelease {
                            sessionJob.isActive && observerJob.isActive && !terminationRequested.isCompleted
                        }
                        val released = managedProcess.awaitRelease()
                        managedProcess.checkDeliverable()?.reason?.let { throw it }
                        released.getOrThrow()
                        sessionJob.ensureActive()
                        complete(outcome.code)
                    }

                    is ObserveOutcome.Abnormal -> {
                        val decided = outcome.decision
                        stdout.releaseOutputBackpressure()
                        stdinWriter.abort(decided.reason ?: processCancellation())
                        if (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null) {
                            fail(decided.reason ?: ProcessException("Process timed out after exit."))
                        } else {
                            finishAfterTermination(outputReaders)
                        }
                    }
                }
            } catch (failure: CancellationException) {
                if (observerJob.isActive) fail(failure)
                throw failure
            } catch (failure: Throwable) {
                fail(rawExitFailure ?: failure)
            }
        }
    }

    private suspend fun finishAfterTermination(outputReaders: List<Job>) {
        stdout.releaseOutputBackpressure()
        stdinWriter.abort(processCancellation())
        val code = process.exitCode.await()
        outputReaders.joinAll()
        readerFailure.load()?.let { throw it }
        if (managed != null) {
            managed.awaitRelease().getOrThrow()
        }
        val decided = managed?.takeIf { it.abnormalDecision.isCompleted }?.abnormalDecision?.getCompleted()
        if (decided != null && (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null)) {
            fail(decided.reason ?: ProcessException("Process timed out after exit."))
            return
        }
        complete(code)
    }

    override suspend fun writeStdin(text: String) {
        stdinWriter.write(text)
    }

    override suspend fun closeStdin() {
        stdinWriter.close()
    }

    override fun close() {
        managed?.claimTermination()
        stdout.releaseOutputBackpressure()
        if (exitCode.isCompleted || !terminationRequested.complete(Unit)) return
        val cancellation = processCancellation()
        stdinWriter.abort(cancellation)
        if (managed != null) {
            managed.close()
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                process.closeAndJoin()
                runCatching { stdinWriter.closeSinkOnce() }.onFailure { failure ->
                    if (scriptObservation != null && failure !is CancellationException) {
                        scriptObservation.recordFailure("pipe.closeStdin", failure)
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                scriptObservation?.recordFailure("pipe.close", failure)
                fail(failure)
            }
        }
    }

    private fun complete(code: Int) {
        sessionJob.ensureActive()
        stdinWriter.markClosed()
        if (!exitCode.complete(code)) return
        stdout.signalTerminal()
        scope.launch {
            if (managed == null && outputEofCount.load() == 2 && !terminationRequested.isCompleted) {
                stdinWriter.abort(ProcessStdinClosedException())
            }
            stdinWriter.close()
            cleanupJob.cancelAndJoin()
            sessionJob.complete()
        }
    }

    private fun fail(failure: Throwable) {
        if (exitCode.completeExceptionally(failure)) {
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

    private suspend fun readOutput(source: CoroutineRawSource) {
        try {
            val output = Buffer()
            while (true) {
                val count = source.readAtMostTo(output, ProcessIoChunkSize)
                if (count < 0L) {
                    outputEofCount.fetchAndAdd(1)
                    break
                }
                if (count > 0L) stdout.append(output.readByteArray(count.toInt()))
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: IOException) {
            val closedByUs = terminationRequested.isCompleted &&
                (managed == null || failure.message == "Process stream is closed.")
            val closedByAbnormal = managed?.abnormalDecision?.isCompleted == true &&
                failure.message == "Process stream is closed."
            if (!closedByUs && !closedByAbnormal) {
                val wrapped = ProcessException("Failed to read process output.", failure)
                readerFailure.compareAndSet(null, wrapped)
                fail(wrapped)
            }
        } catch (failure: Throwable) {
            if (managed != null || !terminationRequested.isCompleted) {
                readerFailure.compareAndSet(null, failure)
                fail(failure)
            }
        }
    }

    private suspend fun releaseAfterSessionEnd() {
        withContext(NonCancellable) {
            if (!exitCode.isCompleted) {
                @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
                exitCode.completeExceptionally(sessionJob.getCancellationException())
            }
            val primary = exitCode.completedFailure()
            if (primary != null) {
                if (managed != null) cleanup.attempt { managed.claimTermination() }
                val cancellation = primary as? CancellationException ?: processCancellation()
                cleanup.attemptObserved(scriptObservation, "pipe.abortStdin") { stdinWriter.abort(cancellation) }
                cleanup.attemptObserved(scriptObservation, "pipe.abortStdout") { stdout.abort(cancellation) }
            }
            cleanup.attemptObserved(scriptObservation, "pipe.closeAndJoin") { process.closeAndJoin() }
            cleanup.attemptObserved(scriptObservation, "pipe.closeStdin") { stdinWriter.closeSinkOnce() }
            val rawExit = process.exitCode.completedFailure()
            if (rawExit != null) {
                scriptObservation?.recordFailure("pipe.rawExit", rawExit)
            } else if (process.exitCode.isCompleted) {
                scriptObservation?.confirmExited()
            }
            releaseFailure = cleanup.failure
            releaseFailure?.let {
                scriptObservation?.recordFailure("pipe.release", it)
                if (primary == null && scriptObservation == null && managed == null) throw it
                if (scriptObservation == null && primary != null && primary !is CancellationException) {
                    ProcessCleanup(primary).record(it)
                }
            }
        }
    }

    private fun processCancellation(cause: Throwable? = null): CancellationException =
        CancellationException(cause?.message ?: "Process session is closed.")
}

private const val ProcessIoChunkSize: Long = 8_192L
