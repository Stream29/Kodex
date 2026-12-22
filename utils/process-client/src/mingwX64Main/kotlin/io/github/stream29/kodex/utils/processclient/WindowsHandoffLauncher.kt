@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
    io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi::class,
)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.osenvironment.windowsCommandLine
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import io.github.stream29.kodex.utils.processclient.winspawn.kodex_open_windows_nul
import io.github.stream29.kodex.utils.processclient.winspawn.kodex_spawn_windows_process
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr
import platform.windows.GetLastError
import platform.windows.ResumeThread

internal actual fun writeHandoffStderrDiagnostic(line: String) {
    runCatching {
        fputs(line, stderr)
        fflush(stderr)
    }
}

public actual suspend fun runHandoffLauncher(command: ProcessCommand): Int {
    currentCoroutineContext().ensureActive()
    return withContext(WindowsProcessStart) {
        currentCoroutineContext().ensureActive()
        command.runWindowsHandoffLauncher()
    }
}

private suspend fun ProcessCommand.runWindowsHandoffLauncher(): Int {
    var nulRead: COpaquePointer? = null
    var nulWrite: COpaquePointer? = null
    var process: COpaquePointer? = null
    var thread: COpaquePointer? = null
    var watch: NativeProcessExit? = null
    var observedExit: Int? = null
    var primaryFailure: Throwable? = null
    val tracker = HandoffCleanupTracker()

    fun openNul(forWrite: Boolean, stage: String): COpaquePointer = memScoped {
        val out = alloc<COpaquePointerVar>()
        val error = kodex_open_windows_nul(if (forWrite) 1 else 0, out.ptr)
        if (error != 0u) throw ProcessException("Failed to open handoff launcher $stage: error $error.")
        requireNotNull(out.value)
    }

    try {
        val readHandle = openNul(forWrite = false, stage = "null stdin")
        nulRead = readHandle
        val writeHandle = openNul(forWrite = true, stage = "null output")
        nulWrite = writeHandle

        currentCoroutineContext().ensureActive()

        val (processHandle, threadHandle) = memScoped {
            val processOut = alloc<COpaquePointerVar>()
            val threadOut = alloc<COpaquePointerVar>()
            val result = kodex_spawn_windows_process(
                processOut.ptr,
                threadOut.ptr,
                windowsCommandLine(executable.windowsProcessPath(), arguments).wcstr.ptr,
                workingDirectory.toString().windowsProcessPath().wcstr.ptr,
                processEnvironment(environment)?.wcstr?.ptr,
                readHandle,
                writeHandle,
                writeHandle,
            )
            if (result != 0) throw ProcessException("Failed to start handoff launcher: error $result.")
            requireNotNull(processOut.value) to requireNotNull(threadOut.value)
        }
        process = processHandle
        thread = threadHandle

        // Attribute list was released inside kodex_spawn_windows_process; release NUL handles right away.
        nulRead = null
        try {
            closeHandle(readHandle)
        } catch (failure: Throwable) {
            tracker.record("close-stdin-null", failure)
            tracker.markUnconfirmed("close-stdin-null")
            throw failure
        }
        nulWrite = null
        try {
            closeHandle(writeHandle)
        } catch (failure: Throwable) {
            tracker.record("close-output-null", failure)
            tracker.markUnconfirmed("close-output-null")
            throw failure
        }

        // Register root-only exit observation (no Job handle) before resuming, then recheck cancellation.
        val exitWatch = watchNativeProcessExit(processHandle.rawValue.toLong(), 0L)
        watch = exitWatch
        currentCoroutineContext().ensureActive()

        val previousSuspendCount = ResumeThread(threadHandle)
        if (previousSuspendCount == UInt.MAX_VALUE) {
            val error = GetLastError()
            throw ProcessException("Failed to resume handoff launcher: error $error.")
        }
        if (previousSuspendCount != 1u && previousSuspendCount != 0u) {
            throw ProcessException("Failed to resume handoff launcher: unexpected suspend count $previousSuspendCount.")
        }
        // Previous suspend count 1 is the expected release; 0 is treated as possibly already running (no restart).
        thread = null
        try {
            closeHandle(threadHandle)
        } catch (failure: Throwable) {
            tracker.record("close-thread", failure)
            tracker.markUnconfirmed("close-thread")
            throw failure
        }

        observedExit = exitWatch.await()
    } catch (failure: Throwable) {
        primaryFailure = failure
    } finally {
        withContext(NonCancellable) {
            val pendingNulRead = nulRead
            nulRead = null
            if (pendingNulRead != null && !tracker.attempt("close-stdin-null") { closeHandle(pendingNulRead) }) {
                tracker.markUnconfirmed("close-stdin-null")
            }
            val pendingNulWrite = nulWrite
            nulWrite = null
            if (pendingNulWrite != null && !tracker.attempt("close-output-null") { closeHandle(pendingNulWrite) }) {
                tracker.markUnconfirmed("close-output-null")
            }

            val watcher = watch
            val hasObservedExit = observedExit != null
            if (watcher != null) {
                if (!hasObservedExit) {
                    val terminated = tracker.attempt("terminate-root") { watcher.terminate() }
                    if (!terminated) tracker.markUnconfirmed("terminate-root")
                    val exited = if (terminated) {
                        tracker.attempt("await-exit") { watcher.awaitTerminated() }
                    } else {
                        false
                    }
                    if (!exited) tracker.markUnconfirmed("await-exit")
                }
                val drained = tracker.attempt("drain-wait") { watcher.close() }
                if (!drained) {
                    // Keep the borrowed process handle open when wait callback drain is unconfirmed.
                    tracker.markUnconfirmed("drain-wait")
                } else {
                    val processHandle = process
                    process = null
                    if (processHandle != null && !tracker.attempt("close-process") { closeHandle(processHandle) }) {
                        tracker.markUnconfirmed("close-process")
                    }
                }
            } else {
                val processHandle = process
                if (processHandle != null) {
                    val terminated = tracker.attempt("terminate-root") { terminateWindowsProcessTree(processHandle, null) }
                    if (!terminated) tracker.markUnconfirmed("terminate-root")
                    val exited = if (terminated) {
                        tracker.attempt("await-exit") { awaitWindowsProcessHandle(processHandle) }
                    } else {
                        false
                    }
                    if (!exited) tracker.markUnconfirmed("await-exit")
                    process = null
                    if (!tracker.attempt("close-process") { closeHandle(processHandle) }) {
                        tracker.markUnconfirmed("close-process")
                    }
                }
            }

            val pendingThread = thread
            thread = null
            if (pendingThread != null && !tracker.attempt("close-thread") { closeHandle(pendingThread) }) {
                tracker.markUnconfirmed("close-thread")
            }
        }
    }

    val unconfirmedMessage = "Windows handoff launcher rollback or handle close could not be confirmed."
    val primary = primaryFailure
    if (primary != null) {
        throw tracker.finalizeFailure(primary, unconfirmedMessage)
    }
    return tracker.finalizeSuccess(checkNotNull(observedExit), unconfirmedMessage)
}
