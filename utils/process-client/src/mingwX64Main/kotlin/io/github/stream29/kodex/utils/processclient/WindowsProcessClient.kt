@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, NativeProcessAdapterApi::class, WindowsProcessEncodingApi::class)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.windowsCommandLine
import io.github.stream29.kodex.utils.osenvironment.windowsEnvironmentBlock
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import io.github.stream29.kodex.utils.processclient.winspawn.kodex_create_process_job
import io.github.stream29.kodex.utils.processclient.winspawn.kodex_create_process_pipe
import io.github.stream29.kodex.utils.processclient.winspawn.kodex_spawn_windows_process
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.windows.CloseHandle
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetLastError
import platform.windows.ResumeThread
import platform.windows.WAIT_OBJECT_0
import platform.windows.WAIT_TIMEOUT
import platform.windows.WaitForSingleObject
import kotlin.time.Duration.Companion.seconds

@NativeProcessAdapterApi
public actual suspend fun startPlatformPipe(
    owner: CoroutineScope,
    prefix: ProcessCommand,
    operand: String?,
): ProcessSession {
    if (operand != null) require('\u0000' !in operand) { "Process operand must not contain NUL." }
    val observation = currentCoroutineContext()[ProcessStartObservation]
    return owner.acquireProcessSession(WindowsProcessStart, observation) {
        owner.requireOpen()
        prefix.startWindowsProcess(owner, operand, observation)
    }
}

internal val WindowsProcessStart = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.ProcessClientIO")

private suspend fun ProcessCommand.startWindowsProcess(
    owner: CoroutineScope,
    operand: String?,
    observation: ProcessStartObservation?,
): ProcessSession {
    val pipes = mutableListOf<ProcessPipe>()
    val streams = mutableListOf<NativeProcessStream>()
    var process: COpaquePointer? = null
    var thread: COpaquePointer? = null
    var job: COpaquePointer? = null
    var watch: NativeProcessExit? = null
    var initialCloseFailed = false
    try {
        fun pipe(parentReads: Boolean): ProcessPipe = ProcessPipe(parentReads).also(pipes::add)
        fun adopt(pipe: ProcessPipe): NativeProcessStream = pipe.adopt().also(streams::add)
        val input = pipe(parentReads = false)
        val output = pipe(parentReads = true)
        val error = pipe(parentReads = true)
        val stdin = adopt(input)
        val stdout = adopt(output)
        val stderr = adopt(error)

        val (processHandle, threadHandle) = memScoped {
            val processOut = alloc<COpaquePointerVar>()
            val threadOut = alloc<COpaquePointerVar>()
            val encodedPrefix = windowsCommandLine(executable.windowsProcessPath(), arguments)
            val commandLine = if (operand == null) encodedPrefix else "$encodedPrefix $operand"
            val result = kodex_spawn_windows_process(
                processOut.ptr, threadOut.ptr, commandLine.wcstr.ptr,
                workingDirectory.toString().windowsProcessPath().wcstr.ptr, processEnvironment(environment)?.wcstr?.ptr,
                input.child, output.child, error.child,
            )
            if (result != 0) throw ProcessException("Failed to start process: error $result.")
            requireNotNull(processOut.value) to requireNotNull(threadOut.value)
        }
        process = processHandle
        thread = threadHandle
        try {
            pipes.forEach { it.closeChild() }
        } catch (failure: Throwable) {
            initialCloseFailed = true
            throw failure
        }
        val jobHandle = memScoped {
            val out = alloc<COpaquePointerVar>()
            val result = kodex_create_process_job(processHandle, out.ptr)
            if (result != 0u) throw ProcessException("Failed to assign process Job Object: error $result.")
            requireNotNull(out.value)
        }
        job = jobHandle
        val exitWatch = watchNativeProcessExit(processHandle.rawValue.toLong(), jobHandle.rawValue.toLong())
        watch = exitWatch
        if (ResumeThread(threadHandle) == UInt.MAX_VALUE) {
            throw ProcessException("Failed to resume process: error ${GetLastError()}.")
        }
        observation?.markMayStillRun()
        thread = null
        try {
            closeHandle(threadHandle)
        } catch (failure: Throwable) {
            initialCloseFailed = true
            throw failure
        }
        return WindowsProcessSession(processHandle, jobHandle, exitWatch, stdin, stdout, stderr, owner, observation)
    } catch (primary: Throwable) {
        throw withContext(NonCancellable) {
            val cleanup = ProcessCleanup()
            var unconfirmed = initialCloseFailed
            streams.forEach { cleanup.attemptObserved(observation, "windows.rollbackRequestCloseStream") { it.requestClose() } }
            val watcher = watch
            if (watcher != null) {
                val terminated = cleanup.attemptObserved(observation, "windows.rollbackTerminate") { watcher.terminate() }
                if (!terminated) unconfirmed = true
                val exited = if (terminated) {
                    cleanup.attemptObserved(observation, "windows.rollbackAwaitTerminated") {
                        watcher.awaitTerminated()
                        observation?.confirmExited()
                    }
                } else {
                    false
                }
                if (!exited) unconfirmed = true
                val watchClosed = cleanup.attemptObserved(observation, "windows.rollbackWatchClose") { watcher.close() }
                if (!watchClosed) unconfirmed = true
                if (observation?.mayStillRun == true) {
                    val finalExit = runCatching { watcher.await() }
                    if (finalExit.isSuccess) {
                        observation.confirmExited()
                    } else {
                        finalExit.exceptionOrNull()?.let {
                            observation.recordFailure("windows.rollbackPostCloseExit", it)
                        }
                    }
                }
                if (watchClosed) {
                    if (!cleanup.attemptObserved(observation, "windows.rollbackCloseJob") { closeHandle(job) }) unconfirmed = true
                    if (!cleanup.attemptObserved(observation, "windows.rollbackCloseProcess") { closeHandle(process) }) unconfirmed = true
                }
            } else {
                val processHandle = process
                if (processHandle != null) {
                    val terminated = cleanup.attemptObserved(observation, "windows.rollbackTerminate") {
                        terminateWindowsProcessTree(processHandle, job)
                    }
                    if (!terminated) unconfirmed = true
                    val exited = if (terminated) {
                        cleanup.attemptObserved(observation, "windows.rollbackAwaitHandle") {
                            awaitWindowsProcessHandle(processHandle)
                            observation?.confirmExited()
                        }
                    } else {
                        false
                    }
                    if (!exited) unconfirmed = true
                }
                if (!cleanup.attemptObserved(observation, "windows.rollbackCloseJob") { closeHandle(job) }) unconfirmed = true
                if (!cleanup.attemptObserved(observation, "windows.rollbackCloseProcess") { closeHandle(process) }) unconfirmed = true
            }
            for (pipe in pipes) {
                if (!cleanup.attemptObserved(observation, "windows.rollbackClosePipeChild") { pipe.closeChild() }) unconfirmed = true
                if (!cleanup.attemptObserved(observation, "windows.rollbackClosePipeParent") { pipe.closeParent() }) unconfirmed = true
            }
            for (stream in streams) {
                if (!cleanup.attemptObserved(observation, "windows.rollbackCloseStream") { stream.close() }) unconfirmed = true
            }
            if (!cleanup.attemptObserved(observation, "windows.rollbackCloseThread") { closeHandle(thread) }) unconfirmed = true
            finalizeRollbackFailure(
                primary = primary,
                cleanupFailure = cleanup.failure,
                unconfirmed = unconfirmed,
                unconfirmedMessage = "Windows process rollback or handle close could not be confirmed.",
            )
        }
    }
}

private class ProcessPipe(parentReads: Boolean) {
    private var parent: COpaquePointer?
    var child: COpaquePointer?
        private set

    init {
        val (parentHandle, childHandle) = memScoped {
            val parentOut = alloc<COpaquePointerVar>()
            val childOut = alloc<COpaquePointerVar>()
            val error = kodex_create_process_pipe(parentOut.ptr, childOut.ptr, if (parentReads) 1 else 0)
            if (error != 0u) throw ProcessException("Failed to create process pipe: error $error.")
            requireNotNull(parentOut.value) to requireNotNull(childOut.value)
        }
        parent = parentHandle
        child = childHandle
    }

    fun adopt(): NativeProcessStream =
        adoptNativeProcessStream(requireNotNull(parent).rawValue.toLong(), terminal = false).also { parent = null }

    fun closeParent() {
        val handle = parent
        parent = null
        closeHandle(handle)
    }

    fun closeChild() {
        val handle = child
        child = null
        closeHandle(handle)
    }
}

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class WindowsProcessSession(
    private val process: COpaquePointer,
    private val job: COpaquePointer,
    private val watch: NativeProcessExit,
    private val input: NativeProcessStream,
    private val output: NativeProcessStream,
    private val error: NativeProcessStream,
    owner: CoroutineScope,
    private val observation: ProcessStartObservation?,
) : ProcessSession {
    override val stdin: CoroutineRawSink = input
    override val stdout: CoroutineRawSource = output
    override val stderr: CoroutineRawSource = error
    private val streams = listOf(input, output, error)
    private val exit = CompletableDeferred<Int>()
    override val exitCode: Deferred<Int> = exit
    private val released = CompletableDeferred<Result<Unit>>()

    // Keep the raw streams (and the job, for descendants) until session close,
    // but the root's exit status never waits for a pipe reader.
    private val lifecycle = owner.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
        var primary: Throwable? = null
        try {
            val code = watch.await()
            observation?.confirmExited()
            exit.complete(code)
            awaitCancellation()
        } catch (_: CancellationException) {
            // Cancellation requests termination; publish its native status below.
        } catch (failure: Throwable) {
            primary = failure
            observation?.recordFailure("windows.exitAwait", failure)
            exit.completeExceptionally(failure)
        } finally {
            withContext(NonCancellable) {
                val cleanup = ProcessCleanup(primary)
                streams.forEach { cleanup.attemptObserved(observation, "windows.requestCloseStream") { it.requestClose() } }
                val terminated = cleanup.attemptObserved(observation, "windows.terminate") { watch.terminate() }
                if (!exit.isCompleted) {
                    if (terminated) {
                        cleanup.attemptObserved(observation, "windows.awaitTerminated") {
                            val code = watch.awaitTerminated()
                            observation?.confirmExited()
                            exit.complete(code)
                        }
                    }
                    cleanup.failure?.let { exit.completeExceptionally(it) }
                }
                val watchClosed = cleanup.attemptObserved(observation, "windows.watchClose") { watch.close() }
                if (observation?.mayStillRun == true) {
                    val finalExit = runCatching { watch.await() }
                    if (finalExit.isSuccess) {
                        observation.confirmExited()
                    } else {
                        finalExit.exceptionOrNull()?.let {
                            observation.recordFailure("windows.postCloseExit", it)
                        }
                    }
                }
                if (watchClosed) {
                    cleanup.attemptObserved(observation, "windows.closeJob") { closeHandle(job) }
                    cleanup.attemptObserved(observation, "windows.closeProcess") { closeHandle(process) }
                }
                for (stream in streams) cleanup.attemptObserved(observation, "windows.closeStream") { stream.close() }
                released.complete(cleanup.result())
            }
        }
    }

    override fun close() {
        streams.forEach { it.requestClose() }
        lifecycle.cancel()
    }

    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close()
        lifecycle.join()
        released.await().getOrThrow()
    }
}

internal suspend fun NativeProcessExit.awaitTerminated(): Int =
    withTimeoutOrNull(7.seconds) { await() }
        ?: throw ProcessException("Timed out waiting for terminated process to exit.")

internal fun awaitWindowsProcessHandle(process: COpaquePointer) {
    when (WaitForSingleObject(process, 7_000u)) {
        WAIT_OBJECT_0 -> Unit
        WAIT_TIMEOUT.toUInt() -> throw ProcessException("Timed out waiting for terminated process handle to exit.")
        else -> throw ProcessException("Failed to wait for terminated process handle: error ${GetLastError()}.")
    }
}

internal fun closeHandle(handle: COpaquePointer?) {
    if (handle != null && CloseHandle(handle) == 0) {
        throw ProcessException("Failed to close process handle: error ${GetLastError()}.")
    }
}

internal fun processEnvironment(overrides: Map<String, String>): String? {
    if (overrides.isEmpty()) return null
    val block = GetEnvironmentStringsW() ?: run {
        val error = GetLastError()
        throw ProcessException("Failed to read process environment: error $error.")
    }
    return try {
        windowsEnvironmentBlock(overrides) { offset -> (block + offset)!!.toKStringFromUtf16() }
    } finally {
        FreeEnvironmentStringsW(block)
    }
}
