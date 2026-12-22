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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.windows.CloseHandle
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetLastError
import platform.windows.ResumeThread
import kotlin.time.Duration.Companion.seconds

internal actual class PlatformProcessClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, ProcessClient {
    actual override suspend fun start(command: ProcessCommand): ProcessSession =
        acquireProcessSession(WindowsProcessStart) {
            requireOpen()
            command.startWindowsProcess(this@PlatformProcessClient)
        }

    actual override fun close() {
        cancel()
    }
}

internal val WindowsProcessStart = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.ProcessClientIO")

private suspend fun ProcessCommand.startWindowsProcess(owner: CoroutineScope): ProcessSession {
    val pipes = mutableListOf<ProcessPipe>()
    val streams = mutableListOf<NativeProcessStream>()
    var process: COpaquePointer? = null
    var thread: COpaquePointer? = null
    var job: COpaquePointer? = null
    var watch: NativeProcessExit? = null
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
            val result = kodex_spawn_windows_process(
                processOut.ptr, threadOut.ptr, windowsCommandLine(executable.windowsProcessPath(), arguments).wcstr.ptr,
                workingDirectory.toString().windowsProcessPath().wcstr.ptr, processEnvironment(environment)?.wcstr?.ptr,
                input.child, output.child, error.child,
            )
            if (result != 0) throw ProcessException("Failed to start process: error $result.")
            requireNotNull(processOut.value) to requireNotNull(threadOut.value)
        }
        process = processHandle
        thread = threadHandle
        pipes.forEach { it.closeChild() }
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
        thread = null
        closeHandle(threadHandle)
        return WindowsProcessSession(processHandle, jobHandle, exitWatch, stdin, stdout, stderr, owner)
    } catch (primary: Throwable) {
        withContext(NonCancellable) {
            val cleanup = ProcessCleanup(primary)
            streams.forEach { cleanup.attempt { it.requestClose() } }
            val terminated = cleanup.attempt {
                val watcher = watch
                if (watcher != null) watcher.terminate()
                else process?.let { terminateWindowsProcessTree(it, job) }
            }
            for (pipe in pipes) {
                cleanup.attempt { pipe.closeChild() }
                cleanup.attempt { pipe.closeParent() }
            }
            for (stream in streams) cleanup.attempt { stream.close() }
            if (terminated) cleanup.attempt { watch?.awaitTerminated() }
            if (cleanup.attempt { watch?.close() }) {
                cleanup.attempt { closeHandle(job) }
                cleanup.attempt { closeHandle(process) }
            }
            cleanup.attempt { closeHandle(thread) }
        }
        throw primary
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
            exit.complete(watch.await())
            awaitCancellation()
        } catch (_: CancellationException) {
            // Cancellation requests termination; publish its native status below.
        } catch (failure: Throwable) {
            primary = failure
            exit.completeExceptionally(failure)
        } finally {
            withContext(NonCancellable) {
                val cleanup = ProcessCleanup(primary)
                streams.forEach { cleanup.attempt { it.requestClose() } }
                val terminated = cleanup.attempt { watch.terminate() }
                if (!exit.isCompleted) {
                    if (terminated) cleanup.attempt { exit.complete(watch.awaitTerminated()) }
                    cleanup.failure?.let { exit.completeExceptionally(it) }
                }
                if (cleanup.attempt { watch.close() }) {
                    cleanup.attempt { closeHandle(job) }
                    cleanup.attempt { closeHandle(process) }
                }
                for (stream in streams) cleanup.attempt { stream.close() }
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

private suspend fun NativeProcessExit.awaitTerminated(): Int =
    withTimeoutOrNull(7.seconds) { await() }
        ?: throw ProcessException("Timed out waiting for terminated process to exit.")

private fun closeHandle(handle: COpaquePointer?) {
    if (handle != null && CloseHandle(handle) == 0) {
        throw ProcessException("Failed to close process handle: error ${GetLastError()}.")
    }
}

private fun processEnvironment(overrides: Map<String, String>): String? {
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
