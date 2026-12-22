@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_create_error_pipe
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_open_dev_null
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
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import platform.posix.close
import platform.posix.errno
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr

internal actual fun writeHandoffStderrDiagnostic(line: String) {
    runCatching {
        fputs(line, stderr)
        fflush(stderr)
    }
}

public actual suspend fun runHandoffLauncher(command: ProcessCommand): Int {
    currentCoroutineContext().ensureActive()
    return withContext(PosixProcessStart) {
        currentCoroutineContext().ensureActive()
        command.runPosixHandoffLauncher()
    }
}

private suspend fun ProcessCommand.runPosixHandoffLauncher(): Int {
    val unadopted = mutableListOf<Int>()
    var execErrorStream: NativeProcessStream? = null
    var child: NativeProcessExit? = null
    var unwatchedPid = 0
    var observedExit: Int? = null
    var primaryFailure: Throwable? = null
    val tracker = HandoffCleanupTracker()

    fun openNull(forWrite: Boolean, label: String): Int {
        val fd = kodex_process_open_dev_null(if (forWrite) 1 else 0)
        if (fd < 0) {
            val code = errno
            throw handoffPosixException("Failed to open $label", code)
        }
        unadopted.add(fd)
        return fd
    }

    fun takeAndClose(fd: Int, stage: String, markFailure: Boolean): ProcessException? {
        if (!unadopted.remove(fd)) return null
        if (close(fd) == 0) return null
        val code = errno
        val failure = handoffPosixException("Failed to close $stage", code)
        if (markFailure) tracker.record(stage, failure, code)
        return failure
    }

    fun closeRemainingUnadopted() {
        for (fd in unadopted.toList()) {
            takeAndClose(fd, "close-fd", markFailure = true)?.let {
                tracker.markUnconfirmed("close-fd")
            }
        }
    }

    suspend fun closeStream(stream: NativeProcessStream, stage: String) {
        try {
            stream.close()
        } catch (failure: IOException) {
            throw ProcessException("Failed to close handoff launcher $stage.")
        }
    }

    try {
        val stdinRead = openNull(forWrite = false, label = "null stdin")
        val outputWrite = openNull(forWrite = true, label = "null stdout")
        val errorWrite = openNull(forWrite = true, label = "null stderr")

        val (execErrorRead, execErrorWrite) = memScoped {
            val descriptors = allocArray<IntVar>(2)
            if (kodex_process_create_error_pipe(descriptors) != 0) {
                throw handoffPosixException("Failed to create startup error pipe", errno)
            }
            val read = descriptors[0]
            val write = descriptors[1]
            unadopted.add(read)
            unadopted.add(write)
            read to write
        }

        val startupRead = try {
            adoptNativeProcessStream(execErrorRead.toLong(), terminal = false).also {
                unadopted.remove(execErrorRead)
                execErrorStream = it
            }
        } catch (_: IOException) {
            throw ProcessException("Failed to adopt handoff launcher startup error pipe.")
        }

        currentCoroutineContext().ensureActive()

        memScoped {
            val pid = alloc<IntVar>()
            val args = if (arguments.isEmpty()) null else allocArray<CPointerVar<ByteVar>>(arguments.size).also { table ->
                arguments.forEachIndexed { index, value -> table[index] = value.cstr.getPointer(this) }
            }
            val overrides = if (environment.isEmpty()) null else allocArray<CPointerVar<ByteVar>>(environment.size).also { table ->
                environment.entries.forEachIndexed { index, (name, value) ->
                    table[index] = "$name=$value".cstr.getPointer(this)
                }
            }
            val result = kodex_spawn_process(
                pid = pid.ptr,
                stdin_read = stdinRead,
                stdin_write = -1,
                output_read = -1,
                output_write = outputWrite,
                error_read = -1,
                error_write = errorWrite,
                exec_error_read = execErrorRead,
                exec_error_write = execErrorWrite,
                executable = executable,
                arguments = args,
                argument_count = arguments.size.toULong(),
                environment_overrides = overrides,
                environment_override_count = environment.size.toULong(),
                working_directory = workingDirectory.toString(),
            )
            if (result != 0) throw handoffPosixException("Failed to start handoff launcher", result)
            unwatchedPid = pid.value
        }

        // Only register the launcher root (processTree = 0); never signal its process group.
        val exit = watchNativeProcessExit(unwatchedPid.toLong(), 0L)
        child = exit

        val postForkClose = ProcessCleanup()
        fun closeChildEnd(fd: Int, stage: String) {
            val failure = takeAndClose(fd, stage, markFailure = true) ?: return
            tracker.markUnconfirmed(stage)
            postForkClose.record(failure)
        }
        closeChildEnd(execErrorWrite, "close-error-write")
        closeChildEnd(stdinRead, "close-stdin-null")
        closeChildEnd(outputWrite, "close-stdout-null")
        closeChildEnd(errorWrite, "close-stderr-null")
        postForkClose.failure?.let { throw it }

        val startupFailure = readPosixExecHandshake(
            stream = startupRead,
            executable = executable,
            workingDirectory = workingDirectory,
            includeTarget = false,
        )
        if (startupFailure != null) throw startupFailure

        // Clear before closing so each owned descriptor is closed at most once.
        execErrorStream = null
        try {
            closeStream(startupRead, "startup error pipe")
        } catch (failure: Throwable) {
            tracker.markUnconfirmed("close-error-read")
            throw failure
        }

        currentCoroutineContext().ensureActive()
        observedExit = exit.await()
    } catch (failure: Throwable) {
        primaryFailure = failure
    } finally {
        withContext(NonCancellable) {
            closeRemainingUnadopted()
            val exit = child
            val hasObservedExit = observedExit != null
            if (!hasObservedExit) {
                if (exit != null) {
                    if (!tracker.attempt("terminate-root") { exit.terminate() }) {
                        tracker.markUnconfirmed("terminate-root")
                    }
                } else if (unwatchedPid > 0) {
                    if (!tracker.attempt("terminate-reap-root") { terminateAndReapUnwatched(unwatchedPid, mayHaveGroup = false) }) {
                        tracker.markUnconfirmed("terminate-reap-root")
                    }
                }
            }
            val pendingErrorStream = execErrorStream
            if (pendingErrorStream != null) {
                execErrorStream = null
                tracker.attempt("request-close-error-read") { pendingErrorStream.requestClose() }
                if (!tracker.attempt("close-error-read") { closeStream(pendingErrorStream, "startup error pipe") }) {
                    tracker.markUnconfirmed("close-error-read")
                }
            }
            if (exit != null) {
                if (!tracker.attempt("close-exit") { exit.close() }) {
                    tracker.markUnconfirmed("close-exit")
                }
                if (!hasObservedExit) {
                    if (!tracker.attempt("await-exit") { exit.await() }) {
                        tracker.markUnconfirmed("await-exit")
                    }
                }
            }
        }
    }

    val unconfirmedMessage = "POSIX handoff launcher rollback or descriptor close could not be confirmed."
    val primary = primaryFailure
    if (primary != null) {
        throw tracker.finalizeFailure(primary, unconfirmedMessage)
    }
    return tracker.finalizeSuccess(checkNotNull(observedExit), unconfirmedMessage)
}

private fun handoffPosixException(action: String, code: Int): ProcessException {
    val symbol = posixErrnoSymbol(code)
    return ProcessException("$action: $symbol ($code).")
}
