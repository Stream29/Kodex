@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.NativeManagedProcessExit
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeProcessStream
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownDecision
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.NativeReadyProcessStream
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.ProcessRollbackUnconfirmed
import io.github.stream29.kodex.utils.processclient.adoptNativeProcessStream
import io.github.stream29.kodex.utils.processclient.currentDeliveryAckJob
import io.github.stream29.kodex.utils.processclient.watchNativeProcessExit
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_open_shell_pty
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_shell_create_error_pipe
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_shell_terminate_and_reap_unwatched
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_spawn_pty_shell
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
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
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
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    actual suspend fun start(
        command: RawProcessCommand,
        operand: String?,
        sessionParent: CoroutineScope,
        scriptObservation: ShellScriptObservation?,
    ): ProcessSession =
        this@PlatformShellClient.acquireShellSession(
            dispatcher = nativeShellStartDispatcher,
            pipe = !command.tty,
            sessionParent = sessionParent,
        ) { sessionScope, sessionJob, awaitHandoff ->
            this@PlatformShellClient.requireOpen()
            if (command.tty) {
                startPosixPtyProcess(command, operand, sessionScope, sessionJob, awaitHandoff, scriptObservation)
            } else {
                startPipeProcess(this@PlatformShellClient, command, operand, awaitHandoff, sessionScope, sessionJob, scriptObservation)
            }
        }

    actual override fun close() {
        cancel()
    }
}

private sealed interface PtyHandshakeWaitOutcome {
    data class Finished(val failure: ProcessException?) : PtyHandshakeWaitOutcome
    data class Aborted(val decision: NativeProcessTeardownDecision) : PtyHandshakeWaitOutcome
    data object AckCancelled : PtyHandshakeWaitOutcome
}

private suspend fun startPosixPtyProcess(
    command: RawProcessCommand,
    operand: String?,
    sessionScope: CoroutineScope,
    sessionJob: CompletableJob,
    awaitHandoff: suspend () -> Unit,
    scriptObservation: ShellScriptObservation?,
): StartedShellSession {
    val unadopted = mutableListOf<Int>()
    var endpoint: NativeProcessStream? = null
    var execErrorStream: NativeProcessStream? = null
    var exit: NativeManagedProcessExit? = null
    var unwatchedPid = 0
    var initialCloseFailed = false
    var handshake: Deferred<ProcessException?>? = null

    fun takeAndClose(fd: Int, label: String): ProcessException? {
        if (!unadopted.remove(fd)) return null
        if (close(fd) == 0) return null
        initialCloseFailed = true
        return posixPtyStartException("Failed to close $label", command.executable, command.workingDirectory, errno)
    }

    fun closeRemainingUnadopted(cleanup: ProcessCleanup) {
        for (fd in unadopted.toList()) {
            takeAndClose(fd, "PTY descriptor")?.let {
                scriptObservation?.recordFailure("posixPty.rollbackCloseFd", it)
                cleanup.record(it)
            }
        }
    }

    suspend fun closeStream(stream: NativeProcessStream, label: String) {
        try {
            stream.close()
        } catch (failure: IOException) {
            throw ProcessException(
                "Failed to close $label for ${command.executable} in ${command.workingDirectory}.",
                failure,
            )
        }
    }

    try {
        val (master, slave) = memScoped {
            val masterFd = alloc<IntVar>()
            val slaveFd = alloc<IntVar>()
            val result = kodex_open_shell_pty(masterFd.ptr, slaveFd.ptr)
            if (result != 0) {
                throw posixPtyStartException("Failed to open PTY for", command.executable, command.workingDirectory, result)
            }
            masterFd.value to slaveFd.value
        }
        unadopted.add(master)
        unadopted.add(slave)

        val (execErrorRead, execErrorWrite) = memScoped {
            val descriptors = allocArray<IntVar>(2)
            if (kodex_shell_create_error_pipe(descriptors) != 0) {
                throw posixPtyStartException("Failed to create startup error pipe for", command.executable, command.workingDirectory, errno)
            }
            descriptors[0] to descriptors[1]
        }
        unadopted.add(execErrorRead)
        unadopted.add(execErrorWrite)

        // Adopt master and startup error read before fork; slave and execErrorWrite stay blocking.
        val readyTerminal = try {
            adoptNativeProcessStream(master.toLong(), terminal = true).also {
                unadopted.remove(master)
                endpoint = it
            } as NativeReadyProcessStream
        } catch (failure: IOException) {
            throw ProcessException(
                "Failed to adopt PTY master for ${command.executable} in ${command.workingDirectory}.",
                failure,
            )
        }
        val startupRead = try {
            adoptNativeProcessStream(execErrorRead.toLong(), terminal = false).also {
                unadopted.remove(execErrorRead)
                execErrorStream = it
            }
        } catch (failure: IOException) {
            throw ProcessException(
                "Failed to adopt startup error pipe for ${command.executable} in ${command.workingDirectory}.",
                failure,
            )
        }

        val deliveryAck = currentDeliveryAckJob()
        currentCoroutineContext().ensureActive()
        sessionScope.ensureActive()
        deliveryAck?.ensureActive()

        val root = memScoped {
            val pid = alloc<IntVar>()
            val argCount = command.argv.size + if (operand != null) 1 else 0
            val argv = allocArray<CPointerVar<ByteVar>>(argCount + 2)
            argv[0] = command.executable.cstr.getPointer(this)
            command.argv.forEachIndexed { index, arg -> argv[index + 1] = arg.cstr.getPointer(this) }
            if (operand != null) argv[command.argv.size + 1] = operand.cstr.getPointer(this)
            argv[argCount + 1] = null
            val environment = command.environment
            val overrides = if (environment.isEmpty()) null else allocArray<CPointerVar<ByteVar>>(environment.size).also { table ->
                environment.entries.forEachIndexed { index, (name, value) ->
                    table[index] = "$name=$value".cstr.getPointer(this)
                }
            }
            val result = kodex_spawn_pty_shell(
                pid = pid.ptr,
                master_fd = master,
                slave_fd = slave,
                exec_error_read = execErrorRead,
                exec_error_write = execErrorWrite,
                environment_overrides = overrides,
                environment_override_count = environment.size.toULong(),
                working_directory = command.workingDirectory.toString(),
                argv = argv,
            )
            if (result != 0) {
                throw posixPtyStartException("Failed to start", command.executable, command.workingDirectory, result)
            }
            unwatchedPid = pid.value
            scriptObservation?.markMayStillRun()
            pid.value.toLong()
        }
        val child = watchNativeProcessExit(root, root) as NativeManagedProcessExit
        exit = child

        // If closing the parent's error write end fails, skip waiting for EOF and roll back.
        val postForkClose = ProcessCleanup()
        takeAndClose(execErrorWrite, "startup error write pipe")?.let(postForkClose::record)
        takeAndClose(slave, "PTY slave")?.let(postForkClose::record)
        postForkClose.failure?.let { throw it }

        val reader = sessionScope.async(start = CoroutineStart.UNDISPATCHED) {
            readPosixPtyExecHandshake(startupRead, command.executable, command.workingDirectory)
        }
        handshake = reader
        when (
            val waitOutcome = select<PtyHandshakeWaitOutcome> {
                reader.onAwait { PtyHandshakeWaitOutcome.Finished(it) }
                child.abnormalDecision.onAwait { PtyHandshakeWaitOutcome.Aborted(it) }
                if (deliveryAck != null) {
                    deliveryAck.onJoin { PtyHandshakeWaitOutcome.AckCancelled }
                }
            }
        ) {
            is PtyHandshakeWaitOutcome.Finished -> {
                handshake = null
                if (waitOutcome.failure != null) throw waitOutcome.failure
            }
            is PtyHandshakeWaitOutcome.Aborted -> {
                if (reader.isCompleted && !reader.isCancelled) {
                    val finished = reader.getCompletionExceptionOrNull() ?: reader.getCompleted()
                    handshake = null
                    if (finished != null) throw finished
                }
                throw waitOutcome.decision.reason ?: CancellationException("PTY startup was terminated.")
            }
            PtyHandshakeWaitOutcome.AckCancelled -> {
                if (reader.isCompleted && !reader.isCancelled) {
                    val finished = reader.getCompletionExceptionOrNull() ?: reader.getCompleted()
                    handshake = null
                    if (finished != null) throw finished
                }
                throw CancellationException("PTY startup was cancelled.")
            }
        }

        execErrorStream = null
        try {
            closeStream(startupRead, "startup error pipe")
        } catch (failure: Throwable) {
            initialCloseFailed = true
            throw failure
        }
        currentCoroutineContext().ensureActive()
        sessionScope.ensureActive()
        child.checkDeliverable()?.let { rejected ->
            throw rejected.reason ?: CancellationException("PTY startup was terminated before delivery.")
        }

        return PosixPtySession(
            terminal = readyTerminal,
            child = child,
            scope = sessionScope,
            sessionJob = sessionJob,
            scriptObservation = scriptObservation,
            awaitHandoff = awaitHandoff,
            requireOutputAck = command.requireOutputAck,
        )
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
            val watcher = exit
            if (watcher != null) {
                cleanup.attemptObserved(scriptObservation, "posixPty.terminate") { watcher.claimTermination() }
            } else if (unwatchedPid > 0) {
                cleanup.attemptObserved(scriptObservation, "posixPty.terminateUnwatched") {
                    terminateAndReapUnwatchedPty(unwatchedPid, scriptObservation)
                }
            }
            cleanup.attemptObserved(scriptObservation, "posixPty.retireError") { execErrorStream?.requestClose() }
            cleanup.attemptObserved(scriptObservation, "posixPty.retireMaster") { endpoint?.requestClose() }
            pendingHandshake?.let { cleanup.attemptObserved(scriptObservation, "posixPty.joinReader") { it.cancelAndJoin() } }
            execErrorStream?.let { cleanup.attemptObserved(scriptObservation, "posixPty.closeError") { closeStream(it, "startup error pipe") } }
            endpoint?.let { cleanup.attemptObserved(scriptObservation, "posixPty.closeMaster") { closeStream(it, "PTY master") } }
            if (watcher != null) {
                cleanup.attemptObserved(scriptObservation, "posixPty.rollbackRelease") { watcher.close() }
                cleanup.attemptObserved(scriptObservation, "posixPty.rollbackExit") {
                    watcher.await()
                    scriptObservation?.confirmExited()
                }
            }
            finalizePtyRollbackFailure(
                primary = primary,
                cleanupFailure = cleanup.failure,
                unconfirmed = initialCloseFailed || cleanup.failure != null,
            )
        }
    }
}

private fun terminateAndReapUnwatchedPty(pid: Int, observation: ShellScriptObservation?) = memScoped {
    val groupErrno = alloc<IntVar>()
    val rootErrno = alloc<IntVar>()
    val waitErrno = alloc<IntVar>()
    val darwinResolved = alloc<IntVar>()
    val status = kodex_shell_terminate_and_reap_unwatched(
        pid = pid,
        may_have_group = 1,
        out_group_errno = groupErrno.ptr,
        out_root_errno = rootErrno.ptr,
        out_wait_errno = waitErrno.ptr,
        out_darwin_resolved = darwinResolved.ptr,
    )
    if (waitErrno.value == 0) observation?.confirmExited()
    if (status == 0) return@memScoped
    val errors = ProcessCleanup()
    if (groupErrno.value != 0) {
        errors.record(ProcessException("Failed to terminate PTY process group $pid: errno ${groupErrno.value}."))
    }
    if (rootErrno.value != 0) {
        errors.record(ProcessException("Failed to terminate PTY process $pid: errno ${rootErrno.value}."))
    }
    if (waitErrno.value != 0) {
        errors.record(ProcessException("Failed to reap PTY process $pid: errno ${waitErrno.value}."))
    }
    errors.failure?.let { throw it }
}

private fun finalizePtyRollbackFailure(
    primary: Throwable,
    cleanupFailure: Throwable?,
    unconfirmed: Boolean,
): Throwable {
    val result = ProcessCleanup(
        if (primary is CancellationException && (cleanupFailure != null || unconfirmed)) {
            CancellationException(primary.message ?: "PTY operation was cancelled.", primary)
        } else {
            primary
        },
    )
    if (cleanupFailure != null && cleanupFailure !== primary) {
        result.record(cleanupFailure)
    }
    if (unconfirmed && !hasRollbackUnconfirmed(result.failure)) {
        result.record(ProcessRollbackUnconfirmed("POSIX PTY rollback or descriptor close could not be confirmed."))
    }
    return result.failure ?: primary
}

private fun hasRollbackUnconfirmed(root: Throwable?): Boolean {
    if (root == null) return false
    val seen = mutableListOf<Throwable>()
    fun visit(current: Throwable): Boolean {
        if (seen.any { it === current }) return false
        seen += current
        if (current is ProcessRollbackUnconfirmed) return true
        if (current.cause?.let(::visit) == true) return true
        return current.suppressedExceptions.any(::visit)
    }
    return visit(root)
}

private suspend fun readPosixPtyExecHandshake(
    stream: NativeProcessStream,
    executable: String,
    workingDirectory: Path,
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
        return ProcessException("Failed to read startup status for $executable in $workingDirectory.", failure)
    }
    if (buffer.size == 0L) return null
    if (buffer.size != 4L) {
        return posixPtyStartException(
            "Failed to start",
            executable,
            workingDirectory,
            EIO,
            "truncated startup error frame (${buffer.size} bytes)",
        )
    }
    val code = buffer.readInt()
    if (code <= 0) {
        return posixPtyStartException(
            "Failed to start",
            executable,
            workingDirectory,
            EIO,
            "invalid startup error frame ($code)",
        )
    }
    return posixPtyStartException("Failed to start", executable, workingDirectory, code)
}

private fun posixPtyStartException(
    action: String,
    executable: String,
    workingDirectory: Path,
    code: Int,
    detail: String? = null,
): ProcessException {
    val symbol = when (code) {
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
    val description = detail ?: strerror(code)?.toKString() ?: "OS error"
    return ProcessException("$action $executable in $workingDirectory: $symbol ($code): $description")
}

@OptIn(ExperimentalAtomicApi::class, ManagedShellSessionApi::class)
private class PosixPtySession(
    private val terminal: NativeReadyProcessStream,
    private val child: NativeManagedProcessExit,
    override val scope: CoroutineScope,
    private val sessionJob: CompletableJob,
    private val scriptObservation: ShellScriptObservation?,
    private val awaitHandoff: suspend () -> Unit,
    requireOutputAck: Boolean = false,
) : StartedShellSession, ManagedShellSession, NativeManagedProcessHandle {
    override val stdout: StdoutBuffer
        field = MutableStdoutBuffer(scope, requireOutputAck = requireOutputAck)
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    override val abnormalDecision: Deferred<NativeProcessTeardownDecision>
        get() = child.abnormalDecision
    private val terminationRequested = CompletableDeferred<Unit>()
    private val outputReaderFailure = AtomicReference<Throwable?>(null)
    private val stdinWriter = ProcessStdinWriter(
        scope = scope,
        sessionJob = sessionJob,
        writeChunk = ::writePtyStdin,
        onWriteFailure = ::handleStdinFailure,
    )

    override val cleanup = ProcessCleanup()
    @Volatile
    override var releaseFailure: Throwable? = null
        private set
    override val cleanupJob = scope.launch(start = CoroutineStart.ATOMIC) {
        try {
            awaitCancellation()
        } finally {
            releaseAfterSessionEnd()
        }
    }
    private val outputReader = scope.launch { consumeOutput() }

    private sealed interface PtyObserveOutcome {
        data class Drained(val code: Int) : PtyObserveOutcome
        data class Abnormal(val decision: NativeProcessTeardownDecision) : PtyObserveOutcome
    }

    init {
        scope.launch {
            val observerJob = currentCoroutineContext().job
            try {
                val outcome = coroutineScope {
                    val naturalDrain = async {
                        val code = child.await()
                        scriptObservation?.confirmExited()
                        // Do not wait for a descendant to close the slave. Keep this
                        // same reader alive until it has drained the available tail.
                        terminal.finishReadsWithoutWaiting()
                        stdinWriter.markClosed()
                        outputReader.join()
                        PtyObserveOutcome.Drained(code)
                    }
                    try {
                        select<PtyObserveOutcome> {
                            naturalDrain.onAwait { it }
                            child.abnormalDecision.onAwait { PtyObserveOutcome.Abnormal(it) }
                        }
                    } finally {
                        naturalDrain.cancel()
                    }
                }

                when (outcome) {
                    is PtyObserveOutcome.Drained -> {
                        val readerErr = outputReaderFailure.load()
                        if (readerErr != null) {
                            fail(readerErr)
                            return@launch
                        }
                        if (terminationRequested.isCompleted) {
                            finishAfterTermination()
                            return@launch
                        }
                        awaitHandoff()
                        scriptObservation?.handoff?.await()
                        if (terminationRequested.isCompleted) {
                            finishAfterTermination()
                            return@launch
                        }
                        child.checkDeliverable()?.let { rejected ->
                            val reason = rejected.reason
                            if (reason == null) finishAfterTermination() else fail(reason)
                            return@launch
                        }
                        child.requestNaturalRelease {
                            sessionJob.isActive &&
                                observerJob.isActive &&
                                !terminationRequested.isCompleted
                        }
                        val releaseCleanup = ProcessCleanup()
                        releaseCleanup.attempt { terminal.close() }
                        releaseCleanup.attempt { child.close() }
                        releaseFailure = releaseCleanup.failure
                        val decided = if (child.abnormalDecision.isCompleted) child.abnormalDecision.getCompleted() else null
                        if (decided != null && (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null)) {
                            fail(decided.reason ?: ProcessException("PTY process timed out before natural release."))
                            return@launch
                        }
                        releaseCleanup.failure?.let {
                            fail(it)
                            return@launch
                        }
                        sessionJob.ensureActive()
                        stdout.signalTerminal()
                        exitCode.complete(outcome.code)
                        cleanupJob.cancel()
                        sessionJob.complete()
                    }

                    is PtyObserveOutcome.Abnormal -> {
                        val decided = outcome.decision
                        stdout.releaseOutputBackpressure()
                        terminal.requestClose()
                        stdinWriter.abort(decided.reason ?: processCancellation())
                        if (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null) {
                            fail(decided.reason ?: ProcessException("PTY process timed out after exit."))
                        } else {
                            finishAfterTermination()
                        }
                    }
                }
            } catch (failure: CancellationException) {
                if (observerJob.isActive) fail(failure)
                throw failure
            } catch (failure: Throwable) {
                scriptObservation?.recordFailure("posixPty.init", failure)
                fail(failure)
            }
        }
    }

    private suspend fun finishAfterTermination() {
        stdout.releaseOutputBackpressure()
        terminal.requestClose()
        stdinWriter.abort(processCancellation())
        outputReader.join()
        val releaseCleanup = ProcessCleanup()
        releaseCleanup.attempt { terminal.close() }
        releaseCleanup.attempt { child.close() }
        releaseFailure = releaseCleanup.failure
        val code = child.await()
        scriptObservation?.confirmExited()
        val decided = if (child.abnormalDecision.isCompleted) child.abnormalDecision.getCompleted() else null
        if (decided != null && (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null)) {
            fail(decided.reason ?: ProcessException("PTY process timed out after exit."))
            return
        }
        releaseCleanup.failure?.let {
            fail(it)
            return
        }
        outputReaderFailure.load()?.let {
            fail(it)
            return
        }
        sessionJob.ensureActive()
        stdout.signalTerminal()
        exitCode.complete(code)
        cleanupJob.cancel()
        sessionJob.complete()
    }

    override fun checkDeliverable(): NativeProcessTeardownDecision? = child.checkDeliverable()

    override fun isExitDeadlineExpired(): Boolean = child.isExitDeadlineExpired()

    override fun requestDeadlineCheck() = child.requestDeadlineCheck()

    override fun requestTerminate(reason: Throwable?): NativeProcessTeardownDecision =
        child.requestTerminate(reason)

    override fun requestTerminate(): Boolean = child.claimTermination()

    override suspend fun awaitRelease() {
        val rawOutcome = child.awaitRelease()
        cleanupJob.join()
        releaseFailure?.let { throw it }
        rawOutcome.getOrThrow()
    }

    override suspend fun writeStdin(text: String) {
        stdinWriter.write(text)
    }

    override suspend fun closeStdin() {
        // Closing stdin only stops input admission. Explicit EOT bytes
        // are delivered unchanged to the terminal line discipline.
        stdinWriter.close()
    }

    override fun close() {
        child.claimTermination()
        stdout.releaseOutputBackpressure()
        if (exitCode.isCompleted || !terminationRequested.complete(Unit)) return
        // Explicitly closing PTY closes the master immediately so continuously writing
        // descendants cannot block session teardown.
        terminal.requestClose()
        stdinWriter.abort(processCancellation())
    }

    private suspend fun writePtyStdin(text: String) {
        val input = Buffer().apply { write(text.encodeToByteArray()) }
        terminal.write(input, input.size)
    }

    private fun handleStdinFailure(failure: Throwable) {
        if (failure is IOException) {
            // The slave can disappear before its exit notification reaches
            // Kotlin. Settle the failed input without overriding root status.
            stdinWriter.abort(failure)
        } else {
            fail(failure)
        }
    }

    private suspend fun consumeOutput() {
        try {
            val output = Buffer()
            while (true) {
                val count = terminal.readAtMostTo(output, 8_192L)
                if (count < 0L) return
                stdout.append(output.readByteArray(count.toInt()))
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: IOException) {
            val retiredByUs = (terminationRequested.isCompleted || child.abnormalDecision.isCompleted) &&
                failure.message == "Process stream is closed."
            if (!retiredByUs) {
                outputReaderFailure.compareAndSet(null, failure)
                fail(failure)
            }
        } catch (failure: Throwable) {
            outputReaderFailure.compareAndSet(null, failure)
            fail(failure)
        }
    }

    private fun fail(failure: Throwable) {
        if (exitCode.completeExceptionally(failure)) sessionJob.cancel(processCancellation(failure))
    }

    private suspend fun releaseAfterSessionEnd() = withContext(NonCancellable) {
        if (!exitCode.isCompleted || exitCode.isCancelled) {
            @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
            val cancellation = sessionJob.getCancellationException()
            exitCode.completeExceptionally(cancellation)
            val primary = exitCode.completedFailure()
            releaseFailure?.let(cleanup::record)
            if (!child.released.isCompleted) {
                cleanup.attemptObserved(scriptObservation, "posixPty.terminate") { child.claimTermination() }
            }
            cleanup.attemptObserved(scriptObservation, "posixPty.retireMaster") { terminal.requestClose() }
            cleanup.attemptObserved(scriptObservation, "posixPty.releaseOutput") { stdout.releaseOutputBackpressure() }
            cleanup.attemptObserved(scriptObservation, "posixPty.abortStdin") { stdinWriter.abort(cancellation) }
            cleanup.attemptObserved(scriptObservation, "posixPty.abortStdout") { stdout.abort(cancellation) }
            cleanup.attemptObserved(scriptObservation, "posixPty.closeMaster") { terminal.close() }
            cleanup.attemptObserved(scriptObservation, "posixPty.release") { child.close() }
            cleanup.attemptObserved(scriptObservation, "posixPty.exit") {
                child.await()
                scriptObservation?.confirmExited()
            }
            releaseFailure = cleanup.failure
            if (scriptObservation == null && primary != null && primary !is CancellationException) {
                releaseFailure?.let { ProcessCleanup(primary).record(it) }
            }
        }
    }

    private fun processCancellation(cause: Throwable? = null): CancellationException =
        CancellationException(cause?.message ?: "Process session is closed.", cause)
}
