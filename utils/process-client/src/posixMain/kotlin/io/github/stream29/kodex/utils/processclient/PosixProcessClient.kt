@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_create_error_pipe
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_create_pipe
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_terminate_and_reap_unwatched
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_spawn_process
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import platform.posix.E2BIG
import platform.posix.EACCES
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.EFAULT
import platform.posix.EINVAL
import platform.posix.EIO
import platform.posix.EISDIR
import platform.posix.ELOOP
import platform.posix.EMFILE
import platform.posix.ENAMETOOLONG
import platform.posix.ENFILE
import platform.posix.ENOENT
import platform.posix.ENOEXEC
import platform.posix.ENOMEM
import platform.posix.ENOSPC
import platform.posix.ENOTDIR
import platform.posix.EPERM
import platform.posix.EROFS
import platform.posix.ETXTBSY
import platform.posix.close
import platform.posix.errno
import platform.posix.strerror

internal val PosixProcessStart = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.ProcessClientIO")

@NativeProcessAdapterApi
public actual suspend fun startPlatformPipe(
    owner: CoroutineScope,
    prefix: ProcessCommand,
    operand: String?,
): ProcessSession {
    if (operand != null) require('\u0000' !in operand) { "Process operand must not contain NUL." }
    val observation = currentCoroutineContext()[ProcessStartObservation]
    return owner.acquireProcessSession(PosixProcessStart, observation) {
        owner.requireOpen()
        prefix.startPosixProcess(owner, operand, observation)
    }
}

private sealed interface HandshakeWaitOutcome {
    data class Finished(val failure: ProcessException?) : HandshakeWaitOutcome
    data class Aborted(val decision: NativeProcessTeardownDecision) : HandshakeWaitOutcome
    data object AckCancelled : HandshakeWaitOutcome
}

private suspend fun ProcessCommand.startPosixProcess(
    ownerScope: CoroutineScope,
    operand: String?,
    observation: ProcessStartObservation?,
): ProcessSession {
    val unadopted = mutableListOf<Int>()
    val streams = mutableListOf<NativeProcessStream>()
    var execErrorStream: NativeProcessStream? = null
    var child: NativeManagedProcessExit? = null
    var unwatchedPid = 0
    var initialCloseFailed = false
    var handshake: Deferred<ProcessException?>? = null

    fun createPipe(errorPipe: Boolean, label: String): Pair<Int, Int> = memScoped {
        val descriptors = allocArray<IntVar>(2)
        val status = if (errorPipe) kodex_process_create_error_pipe(descriptors) else kodex_process_create_pipe(descriptors)
        if (status != 0) {
            throw posixStartException("Failed to create $label", executable, workingDirectory, errno)
        }
        val read = descriptors[0]
        val write = descriptors[1]
        unadopted.add(read)
        unadopted.add(write)
        read to write
    }

    fun adopt(fd: Int, label: String, trackAsDataStream: Boolean): NativeProcessStream = try {
        adoptNativeProcessStream(fd.toLong(), terminal = false).also {
            unadopted.remove(fd)
            if (trackAsDataStream) streams.add(it) else execErrorStream = it
        }
    } catch (failure: IOException) {
        throw ProcessException("Failed to adopt $label for $executable in $workingDirectory.", failure)
    }

    fun takeAndClose(fd: Int, label: String): ProcessException? {
        if (!unadopted.remove(fd)) return null
        if (close(fd) == 0) return null
        initialCloseFailed = true
        return posixStartException("Failed to close $label", executable, workingDirectory, errno)
    }

    fun closeRemainingUnadopted(cleanup: ProcessCleanup) {
        for (fd in unadopted.toList()) {
            takeAndClose(fd, "process pipe")?.let {
                observation?.recordFailure("posix.rollbackCloseFd", it)
                cleanup.record(it)
            }
        }
    }

    suspend fun closeStream(stream: NativeProcessStream, label: String) {
        try {
            stream.close()
        } catch (failure: IOException) {
            throw ProcessException("Failed to close $label for $executable in $workingDirectory.", failure)
        }
    }

    try {
        val (stdinRead, stdinWrite) = createPipe(errorPipe = false, label = "stdin pipe")
        val (outputRead, outputWrite) = createPipe(errorPipe = false, label = "stdout pipe")
        val (errorRead, errorWrite) = createPipe(errorPipe = false, label = "stderr pipe")
        val (execErrorRead, execErrorWrite) = createPipe(errorPipe = true, label = "startup error pipe")
        // Initialize the reactor and adopt all parent ends (including startup error read)
        // before spawning. The child ends and execErrorWrite stay blocking.
        val stdin = adopt(stdinWrite, "stdin pipe", trackAsDataStream = true)
        val stdout = adopt(outputRead, "stdout pipe", trackAsDataStream = true)
        val stderr = adopt(errorRead, "stderr pipe", trackAsDataStream = true)
        val startupRead = adopt(execErrorRead, "startup error pipe", trackAsDataStream = false)

        val deliveryAck = currentDeliveryAckJob()
        currentCoroutineContext().ensureActive()
        ownerScope.ensureActive()
        deliveryAck?.ensureActive()

        memScoped {
            val pid = alloc<IntVar>()
            // C adds argv[0] and the terminator to this counted argument list.
            val argCount = arguments.size + if (operand != null) 1 else 0
            val args = if (argCount == 0) null else allocArray<CPointerVar<ByteVar>>(argCount).also { table ->
                arguments.forEachIndexed { index, value -> table[index] = value.cstr.getPointer(this) }
                if (operand != null) table[arguments.size] = operand.cstr.getPointer(this)
            }
            val overrides = if (environment.isEmpty()) null else allocArray<CPointerVar<ByteVar>>(environment.size).also { table ->
                environment.entries.forEachIndexed { index, (name, value) ->
                    table[index] = "$name=$value".cstr.getPointer(this)
                }
            }
            val result = kodex_spawn_process(
                pid = pid.ptr,
                stdin_read = stdinRead,
                stdin_write = stdinWrite,
                output_read = outputRead,
                output_write = outputWrite,
                error_read = errorRead,
                error_write = errorWrite,
                exec_error_read = execErrorRead,
                exec_error_write = execErrorWrite,
                executable = executable,
                arguments = args,
                argument_count = argCount.toULong(),
                environment_overrides = overrides,
                environment_override_count = environment.size.toULong(),
                working_directory = workingDirectory.toString(),
            )
            if (result != 0) throw posixStartException("Failed to start", executable, workingDirectory, result)
            unwatchedPid = pid.value
            observation?.markMayStillRun()
        }
        val exit = watchNativeProcessExit(unwatchedPid.toLong(), unwatchedPid.toLong()) as NativeManagedProcessExit
        child = exit

        // Closing the parent's error write end must happen immediately after registering the
        // watcher. If closing it fails, skip waiting for an EOF that may never arrive.
        val postForkClose = ProcessCleanup()
        takeAndClose(execErrorWrite, "startup error write pipe")?.let(postForkClose::record)
        takeAndClose(stdinRead, "child stdin pipe")?.let(postForkClose::record)
        takeAndClose(outputWrite, "child stdout pipe")?.let(postForkClose::record)
        takeAndClose(errorWrite, "child stderr pipe")?.let(postForkClose::record)
        postForkClose.failure?.let { throw it }

        val reader = ownerScope.async(start = CoroutineStart.UNDISPATCHED) {
            readPosixExecHandshake(startupRead, executable, workingDirectory)
        }
        handshake = reader
        when (
            val waitOutcome = select<HandshakeWaitOutcome> {
                reader.onAwait { HandshakeWaitOutcome.Finished(it) }
                exit.abnormalDecision.onAwait { HandshakeWaitOutcome.Aborted(it) }
                if (deliveryAck != null) {
                    deliveryAck.onJoin { HandshakeWaitOutcome.AckCancelled }
                }
            }
        ) {
            is HandshakeWaitOutcome.Finished -> {
                handshake = null
                if (waitOutcome.failure != null) throw waitOutcome.failure
            }
            is HandshakeWaitOutcome.Aborted -> {
                if (reader.isCompleted && !reader.isCancelled) {
                    val finished = reader.getCompletionExceptionOrNull() ?: reader.getCompleted()
                    handshake = null
                    if (finished != null) throw finished
                }
                throw waitOutcome.decision.reason ?: CancellationException("Process startup was terminated.")
            }
            HandshakeWaitOutcome.AckCancelled -> {
                if (reader.isCompleted && !reader.isCancelled) {
                    val finished = reader.getCompletionExceptionOrNull() ?: reader.getCompleted()
                    handshake = null
                    if (finished != null) throw finished
                }
                throw CancellationException("Process startup was cancelled.")
            }
        }

        // Complete cleanup of the acquisition-only error pipe and recheck liveness
        // and the single teardown decision before constructing the session.
        execErrorStream = null
        try {
            closeStream(startupRead, "startup error pipe")
        } catch (failure: Throwable) {
            initialCloseFailed = true
            throw failure
        }
        currentCoroutineContext().ensureActive()
        ownerScope.ensureActive()
        exit.checkDeliverable()?.let { rejected ->
            throw rejected.reason ?: CancellationException("Process startup was terminated before delivery.")
        }

        return PosixProcessSession(stdin, stdout, stderr, exit, ownerScope, observation)
    } catch (failure: Throwable) {
        val pendingHandshake = handshake
        val completedChildFailure = if (
            failure is CancellationException &&
            pendingHandshake != null &&
            pendingHandshake.isCompleted &&
            !pendingHandshake.isCancelled
        ) {
            pendingHandshake.getCompletionExceptionOrNull() ?: pendingHandshake.getCompleted()
        } else {
            null
        }
        val primary = completedChildFailure ?: failure
        throw withContext(NonCancellable) {
            val cleanup = ProcessCleanup()
            closeRemainingUnadopted(cleanup)
            val exit = child
            if (exit != null) {
                cleanup.attemptObserved(observation, "posix.rollbackTerminate") {
                    if (exit.isExitDeadlineExpired()) exit.requestDeadlineCheck() else exit.requestTerminate()
                }
            } else if (unwatchedPid > 0) {
                cleanup.attemptObserved(observation, "posix.rollbackUnwatched") {
                    terminateAndReapUnwatched(unwatchedPid, mayHaveGroup = true, observation = observation)
                }
            }
            cleanup.attemptObserved(observation, "posix.rollbackRequestCloseErrorPipe") { execErrorStream?.requestClose() }
            streams.forEach { cleanup.attemptObserved(observation, "posix.rollbackRequestCloseStream") { it.requestClose() } }
            pendingHandshake?.let { cleanup.attemptObserved(observation, "posix.rollbackCancelHandshake") { it.cancelAndJoin() } }
            execErrorStream?.let { cleanup.attemptObserved(observation, "posix.rollbackCloseErrorPipe") { closeStream(it, "startup error pipe") } }
            for (stream in streams) cleanup.attemptObserved(observation, "posix.rollbackCloseStream") { closeStream(stream, "process pipe") }
            if (exit != null) {
                cleanup.attemptObserved(observation, "posix.rollbackExitAwait") {
                    exit.await()
                    observation?.confirmExited()
                }
                cleanup.attemptObserved(observation, "posix.rollbackWatchClose") { exit.close() }
            }
            finalizeRollbackFailure(
                primary = primary,
                cleanupFailure = cleanup.failure,
                unconfirmed = initialCloseFailed || cleanup.failure != null,
                unconfirmedMessage = "POSIX process rollback or descriptor close could not be confirmed.",
            )
        }
    }
}

internal fun terminateAndReapUnwatched(
    pid: Int,
    mayHaveGroup: Boolean,
    observation: ProcessStartObservation? = null,
): Unit = memScoped {
    val groupErrno = alloc<IntVar>()
    val rootErrno = alloc<IntVar>()
    val waitErrno = alloc<IntVar>()
    val darwinResolved = alloc<IntVar>()
    val status = kodex_process_terminate_and_reap_unwatched(
        pid = pid,
        may_have_group = if (mayHaveGroup) 1 else 0,
        out_group_errno = groupErrno.ptr,
        out_root_errno = rootErrno.ptr,
        out_wait_errno = waitErrno.ptr,
        out_darwin_resolved = darwinResolved.ptr,
    )
    if (waitErrno.value == 0) observation?.confirmExited()
    if (status == 0) return@memScoped
    val errors = ProcessCleanup()
    if (groupErrno.value != 0) {
        errors.record(ProcessException("Failed to terminate process group $pid: errno ${groupErrno.value}."))
    }
    if (rootErrno.value != 0) {
        errors.record(ProcessException("Failed to terminate process $pid: errno ${rootErrno.value}."))
    }
    if (waitErrno.value != 0) {
        errors.record(ProcessException("Failed to reap process $pid: errno ${waitErrno.value}."))
    }
    errors.failure?.let { throw it }
}

internal suspend fun readPosixExecHandshake(
    stream: NativeProcessStream,
    executable: String,
    workingDirectory: Path,
    includeTarget: Boolean = true,
): ProcessException? {
    val buffer = Buffer()
    try {
        while (buffer.size < 4L) {
            val count = stream.readAtMostTo(buffer, 4L - buffer.size)
            if (count < 0L) break
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IOException) {
        return if (includeTarget) {
            ProcessException("Failed to read startup status for $executable in $workingDirectory.", failure)
        } else {
            ProcessException("Failed to read handoff launcher startup status.")
        }
    }
    if (buffer.size == 0L) return null
    if (buffer.size != 4L) {
        return if (includeTarget) {
            posixStartException(
                "Failed to start",
                executable,
                workingDirectory,
                EIO,
                "truncated startup error frame (${buffer.size} bytes)",
            )
        } else {
            ProcessException("Failed to start handoff launcher: EIO ($EIO): truncated startup error frame (${buffer.size} bytes)")
        }
    }
    val code = buffer.readInt()
    if (code <= 0) {
        return if (includeTarget) {
            posixStartException(
                "Failed to start",
                executable,
                workingDirectory,
                EIO,
                "invalid startup error frame ($code)",
            )
        } else {
            ProcessException("Failed to start handoff launcher: EIO ($EIO): invalid startup error frame ($code)")
        }
    }
    return if (includeTarget) {
        posixStartException("Failed to start", executable, workingDirectory, code)
    } else {
        ProcessException("Failed to start handoff launcher: ${posixErrnoSymbol(code)} ($code).")
    }
}

private fun posixStartException(
    action: String,
    executable: String,
    workingDirectory: Path,
    code: Int,
    detail: String? = null,
): ProcessException {
    val symbol = posixErrnoSymbol(code)
    val description = detail ?: strerror(code)?.toKString() ?: "OS error"
    return ProcessException("$action $executable in $workingDirectory: $symbol ($code): $description")
}

internal fun posixErrnoSymbol(code: Int): String = when (code) {
    ENOENT -> "ENOENT"
    EACCES -> "EACCES"
    ENOTDIR -> "ENOTDIR"
    ENOEXEC -> "ENOEXEC"
    E2BIG -> "E2BIG"
    EIO -> "EIO"
    ENOMEM -> "ENOMEM"
    EMFILE -> "EMFILE"
    ENFILE -> "ENFILE"
    ELOOP -> "ELOOP"
    ENAMETOOLONG -> "ENAMETOOLONG"
    EPERM -> "EPERM"
    EROFS -> "EROFS"
    ETXTBSY -> "ETXTBSY"
    EAGAIN -> "EAGAIN"
    EBADF -> "EBADF"
    EFAULT -> "EFAULT"
    ENOSPC -> "ENOSPC"
    EINVAL -> "EINVAL"
    EISDIR -> "EISDIR"
    else -> "errno"
}

private class PosixProcessSession(
    private val processStdin: NativeProcessStream,
    private val processStdout: NativeProcessStream,
    private val processStderr: NativeProcessStream,
    private val processExit: NativeManagedProcessExit,
    ownerScope: CoroutineScope,
    private val observation: ProcessStartObservation?,
) : NativeManagedProcessSession {
    override val stdin: CoroutineRawSink = processStdin
    override val stdout: CoroutineRawSource = processStdout
    override val stderr: CoroutineRawSource = processStderr
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    override val abnormalDecision: Deferred<NativeProcessTeardownDecision>
        get() = processExit.abnormalDecision
    private val closeRequested = CompletableDeferred<Unit>()
    private val releaseResult = CompletableDeferred<Result<Unit>>()

    // This child exists even if cancellation races with session handoff. Its
    // owner cannot finish until pending I/O is invalidated and the child reaped.
    private val lifecycle = ownerScope.launch(start = CoroutineStart.ATOMIC) {
        try {
            val exitPublisher = launch { publishExit() }
            try {
                select<Unit> {
                    closeRequested.onAwait { }
                    processExit.abnormalDecision.onAwait { }
                    // close() below is the single place that collects release errors.
                    processExit.released.onJoin { }
                }
            } finally {
                exitPublisher.cancel()
            }
        } finally {
            if (!processExit.released.isCompleted && !processExit.abnormalDecision.isCompleted) {
                if (processExit.isExitDeadlineExpired()) processExit.requestDeadlineCheck()
                else processExit.requestTerminate()
            }
            closeStreamsOnly()
            withContext(NonCancellable) {
                val cleanup = ProcessCleanup()
                cleanup.attemptObserved(observation, "posix.closeStdin") { processStdin.close() }
                cleanup.attemptObserved(observation, "posix.closeStdout") { processStdout.close() }
                cleanup.attemptObserved(observation, "posix.closeStderr") { processStderr.close() }
                cleanup.attemptObserved(observation, "posix.watchClose") { processExit.close() }
                publishExit()
                releaseResult.complete(cleanup.result())
            }
        }
    }

    override fun checkDeliverable(): NativeProcessTeardownDecision? = processExit.checkDeliverable()

    override fun isExitDeadlineExpired(): Boolean = processExit.isExitDeadlineExpired()

    override fun requestDeadlineCheck() = processExit.requestDeadlineCheck()

    override fun requestTerminate(reason: Throwable?): NativeProcessTeardownDecision =
        processExit.requestTerminate(reason)

    override fun requestNaturalRelease(canSeal: () -> Boolean) =
        processExit.requestNaturalRelease { lifecycle.isActive && canSeal() }

    override suspend fun awaitRelease(): Result<Unit> = releaseResult.await()

    private fun closeStreamsOnly() {
        processStdin.requestClose()
        processStdout.requestClose()
        processStderr.requestClose()
    }

    override fun close() {
        if (!processExit.abnormalDecision.isCompleted) {
            if (processExit.isExitDeadlineExpired()) processExit.requestDeadlineCheck()
            else processExit.requestTerminate()
        }
        closeStreamsOnly()
        closeRequested.complete(Unit)
    }

    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close()
        lifecycle.join()
        releaseResult.await().getOrThrow()
    }

    private suspend fun publishExit() {
        if (exitCode.isCompleted) return
        try {
            val code = processExit.await()
            observation?.confirmExited()
            exitCode.complete(code)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            observation?.recordFailure("posix.exitAwait", failure)
            exitCode.completeExceptionally(failure)
        }
    }
}
