@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.windowsCommandLine
import io.github.stream29.kodex.utils.osenvironment.windowsEnvironmentBlock
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import io.github.stream29.kodex.utils.processclient.NativeProcessExit
import io.github.stream29.kodex.utils.processclient.NativeProcessStream
import io.github.stream29.kodex.utils.processclient.ProcessCleanup
import io.github.stream29.kodex.utils.processclient.adoptNativeProcessStream
import io.github.stream29.kodex.utils.processclient.watchNativeProcessExit
import io.github.stream29.kodex.utils.shellclient.conpty.kodex_close_windows_pseudo_console
import io.github.stream29.kodex.utils.shellclient.conpty.kodex_create_pty_job
import io.github.stream29.kodex.utils.shellclient.conpty.kodex_spawn_windows_pty
import io.github.stream29.kodex.utils.shellclient.conpty.kodex_terminate_pty_tree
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
import kotlinx.coroutines.CompletableJob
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import platform.windows.CloseHandle
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetLastError
import platform.windows.ResumeThread
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.seconds

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    actual suspend fun start(
        command: RawProcessCommand,
        operand: String?,
        sessionParent: CoroutineScope,
        scriptObservation: ShellScriptObservation?,
    ): ProcessSession =
        acquireShellSession(
            dispatcher = nativeShellStartDispatcher,
            pipe = !command.tty,
            sessionParent = sessionParent,
        ) { sessionScope, sessionJob, awaitHandoff ->
            requireOpen()
            if (command.tty) {
                command.startWindowsPtyProcess(operand, sessionScope, sessionJob, scriptObservation)
            } else {
                startPipeProcess(this@PlatformShellClient, command, operand, awaitHandoff, sessionScope, sessionJob, scriptObservation)
            }
        }

    actual override fun close() {
        cancel()
    }
}

internal val WindowsPtyClose = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE, "Kodex.ShellPipeIO.Close")

private suspend fun RawProcessCommand.startWindowsPtyProcess(
    operand: String?,
    sessionScope: CoroutineScope,
    sessionJob: CompletableJob,
    scriptObservation: ShellScriptObservation?,
): StartedShellSession {
    val native = memScoped {
        val process = alloc<COpaquePointerVar>()
        val thread = alloc<COpaquePointerVar>()
        val console = alloc<COpaquePointerVar>()
        val stdin = alloc<COpaquePointerVar>()
        val output = alloc<COpaquePointerVar>()
        val encodedPrefix = windowsCommandLine(executable.windowsProcessPath(), argv)
        val commandLine = if (operand == null) encodedPrefix else "$encodedPrefix $operand"
        val result = kodex_spawn_windows_pty(
            process.ptr, thread.ptr, console.ptr, stdin.ptr, output.ptr,
            commandLine.wcstr.ptr, workingDirectory.windowsPath().wcstr.ptr,
            ptyEnvironment(environment)?.wcstr?.ptr, DefaultPtyColumns.toShort(), DefaultPtyRows.toShort(),
        )
        if (result != 0) throw ProcessException("Failed to start Windows pseudoterminal: error $result.")
        SpawnedPty(
            requireNotNull(process.value), requireNotNull(thread.value), requireNotNull(console.value),
            requireNotNull(stdin.value), requireNotNull(output.value),
        )
    }
    var thread: COpaquePointer? = native.thread
    var job: COpaquePointer? = null
    var watch: NativeProcessExit? = null
    var input: NativeProcessStream? = null
    var output: NativeProcessStream? = null
    try {
        val jobHandle = memScoped {
            val out = alloc<COpaquePointerVar>()
            val error = kodex_create_pty_job(native.process, out.ptr)
            if (error != 0u) throw ProcessException("Failed to assign pseudoterminal Job Object: error $error.")
            requireNotNull(out.value)
        }
        job = jobHandle
        val stdin = adoptNativeProcessStream(native.stdin.rawValue.toLong(), terminal = true)
        input = stdin
        val stdout = adoptNativeProcessStream(native.output.rawValue.toLong(), terminal = true)
        output = stdout
        val exitWatch = watchNativeProcessExit(native.process.rawValue.toLong(), jobHandle.rawValue.toLong())
        watch = exitWatch
        if (ResumeThread(native.thread) == UInt.MAX_VALUE) {
            throw ProcessException("Failed to resume process: error ${GetLastError()}.")
        }
        scriptObservation?.markMayStillRun()
        thread = null
        closeHandle(native.thread)
        return WindowsPtySession(
            process = native.process,
            job = jobHandle,
            console = native.console,
            watch = exitWatch,
            input = stdin,
            output = stdout,
            sessionScope = sessionScope,
            sessionJob = sessionJob,
            requireOutputAck = requireOutputAck,
            scriptObservation = scriptObservation,
        )
    } catch (primary: Throwable) {
        withContext(NonCancellable) {
            val cleanup = if (scriptObservation != null && primary is CancellationException) {
                ProcessCleanup()
            } else {
                ProcessCleanup(primary)
            }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackRequestCloseInput") { input?.requestClose() }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackRequestCloseOutput") { output?.requestClose() }
            val terminated = cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackTerminate") {
                val watcher = watch
                if (watcher != null) watcher.terminate()
                else {
                    val error = kodex_terminate_pty_tree(native.process, job)
                    if (error != 0u) throw ProcessException("Failed to terminate pseudoterminal process tree: error $error.")
                }
            }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseInput") { input?.close() ?: closeHandle(native.stdin) }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseOutput") { output?.close() ?: closeHandle(native.output) }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseConsole") { closeWindowsConsole(native.console) }
            if (terminated) {
                cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackAwaitTerminated") {
                    watch?.let { watcher ->
                        watcher.awaitTerminated()
                        scriptObservation?.confirmExited()
                    }
                }
            }
            val watchClosed = cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackWatchClose") { watch?.close() }
            watch?.let { watcher ->
                if (scriptObservation?.mayStillRun == true) {
                    val finalExit = runCatching { watcher.await() }
                    if (finalExit.isSuccess) {
                        scriptObservation.confirmExited()
                    } else {
                        finalExit.exceptionOrNull()?.let {
                            scriptObservation.recordFailure("windowsPty.rollbackPostCloseExit", it)
                        }
                    }
                }
            }
            if (watchClosed) {
                cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseJob") { closeHandle(job) }
                cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseProcess") { closeHandle(native.process) }
            }
            cleanup.attemptObserved(scriptObservation, "windowsPty.rollbackCloseThread") { closeHandle(thread) }
            if (scriptObservation != null) {
                cleanup.failure?.takeUnless { it === primary }?.let {
                    scriptObservation.recordFailure("windowsPty.rollback", it)
                }
            }
        }
        throw primary
    }
}

private class SpawnedPty(
    val process: COpaquePointer,
    val thread: COpaquePointer,
    val console: COpaquePointer,
    val stdin: COpaquePointer,
    val output: COpaquePointer,
)

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class WindowsPtySession(
    private val process: COpaquePointer,
    private val job: COpaquePointer,
    private val console: COpaquePointer,
    private val watch: NativeProcessExit,
    private val input: NativeProcessStream,
    private val output: NativeProcessStream,
    sessionScope: CoroutineScope,
    private val sessionJob: CompletableJob,
    requireOutputAck: Boolean = false,
    private val scriptObservation: ShellScriptObservation? = null,
) : StartedShellSession {
    override val scope = sessionScope
    override val stdout: StdoutBuffer
        field = MutableStdoutBuffer(scope, requireOutputAck = requireOutputAck)
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    private val explicitClose = AtomicBoolean(false)
    private val abortingPipes = AtomicBoolean(false)
    private val stoppingInput = AtomicBoolean(false)
    private val primaryFailure = AtomicReference<Throwable?>(null)
    private var consoleClosed = false // Only the lifecycle coroutine calls closeConsole.
    private val stdinWriter = ProcessStdinWriter(
        scope = scope,
        sessionJob = sessionJob,
        writeContext = Dispatchers.Default,
        writeChunk = ::writeConPtyStdin,
        onWriteFailure = ::handleStdinFailure,
    )

    override val cleanup = ProcessCleanup()
    @Volatile
    override var releaseFailure: Throwable? = null
        private set
    private var guardFailure: Throwable? = null

    // Still runs when the lifecycle coroutine is inside a non-cancellable,
    // blocking ClosePseudoConsole on Windows builds before 24H2.
    private val cancellationGuard = scope.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
        try {
            awaitCancellation()
        } finally {
            if (sessionJob.isCancelled) {
                abortPipes()
                guardFailure = runCatching { watch.terminate() }.exceptionOrNull()
            }
        }
    }

    private val reader = scope.launch(Dispatchers.Default) {
        try {
            val buffer = Buffer()
            while (true) {
                val size = output.readAtMostTo(buffer, 8_192L)
                if (size < 0L) break
                stdout.append(buffer.readByteArray(size.toInt()))
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: IOException) {
            if (!abortingPipes.load()) fail(failure)
        } catch (failure: Throwable) {
            fail(failure)
        }
    }

    override val cleanupJob = scope.launch(Dispatchers.Default, start = CoroutineStart.ATOMIC) {
        var result: Int? = null
        var cancellation: CancellationException? = null
        try {
            val code = watch.await()
            scriptObservation?.confirmExited()
            stoppingInput.store(true)
            stdinWriter.abort(ProcessStdinClosedException())
            input.requestClose()
            // Pre-24H2 can block until pending output is read; 24H2+
            // returns without waiting for it. In both cases await pipe EOF.
            closeConsole()
            reader.join()
            ensureActive()
            stdout.signalTerminal()
            result = code
        } catch (failure: CancellationException) {
            @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
            cancellation = if (sessionJob.isCancelled) sessionJob.getCancellationException() else failure
        } catch (failure: Throwable) {
            scriptObservation?.recordFailure("windowsPty.lifecycle", failure)
            // The reader may have failed while closeConsole was blocked. Its
            // failure stays primary, but closeConsole will not be tried again.
            primaryFailure.compareAndExchange(null, failure)?.let { first ->
                cleanup.record(first)
                cleanup.record(failure)
            }
        } finally {
            withContext(NonCancellable) {
                val primary = primaryFailure.load()
                cleanup.recordNonCancellation(primary)
                val awaitTermination = if (result == null) {
                    cleanup.attemptObserved(scriptObservation, "windowsPty.abortPipes") { abortPipes() }
                    val terminated = cleanup.attemptObserved(scriptObservation, "windowsPty.terminate") { watch.terminate() }
                    val cause = primary ?: cancellation ?: cleanup.failure
                        ?: CancellationException("Process session is closed.")
                    cleanup.attemptObserved(scriptObservation, "windowsPty.abortStdin") { stdinWriter.abort(cause) }
                    cleanup.attemptObserved(scriptObservation, "windowsPty.abortStdout") { stdout.abort(cause) }
                    terminated
                } else {
                    false
                }
                cleanup.attemptObserved(scriptObservation, "windowsPty.closeInput") { input.close() }
                cleanup.attemptObserved(scriptObservation, "windowsPty.closeOutput") { output.close() }
                cleanup.attemptObserved(scriptObservation, "windowsPty.closeConsole") { closeConsole() }
                if (awaitTermination) {
                    cleanup.attemptObserved(scriptObservation, "windowsPty.awaitTerminated") {
                        watch.awaitTerminated()
                        scriptObservation?.confirmExited()
                    }
                }
                val watchClosed = cleanup.attemptObserved(scriptObservation, "windowsPty.watchClose") { watch.close() }
                if (scriptObservation?.mayStillRun == true) {
                    val finalExit = runCatching { watch.await() }
                    if (finalExit.isSuccess) {
                        scriptObservation.confirmExited()
                    } else {
                        finalExit.exceptionOrNull()?.let {
                            scriptObservation.recordFailure("windowsPty.postCloseExit", it)
                        }
                    }
                }
                if (watchClosed) {
                    cleanup.attemptObserved(scriptObservation, "windowsPty.closeJob") { closeHandle(job) }
                    cleanup.attemptObserved(scriptObservation, "windowsPty.closeProcess") { closeHandle(process) }
                }
                cancellationGuard.cancelAndJoin()
                guardFailure?.let {
                    scriptObservation?.recordFailure("windowsPty.cancellationGuardTerminate", it)
                    cleanup.record(it)
                }
                val primaryOrCancellation = primary ?: cancellation
                releaseFailure = cleanup.failure?.takeUnless { it === primaryOrCancellation }
                val failure = if (scriptObservation != null && primary == null && cancellation != null) {
                    cleanup.failure?.let { scriptObservation.recordFailure("windowsPty.release", it) }
                    cancellation
                } else {
                    val outcome = ProcessCleanup(primaryOrCancellation)
                    cleanup.failure?.let {
                        scriptObservation?.recordFailure("windowsPty.release", it)
                        outcome.record(it)
                    }
                    outcome.failure
                }
                if (failure != null) exitCode.completeExceptionally(failure)
                else exitCode.complete(requireNotNull(result))
                sessionJob.complete()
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
        stdout.releaseOutputBackpressure()
        if (exitCode.isCompleted || !explicitClose.compareAndSet(false, true)) return
        abortPipes()
        stdinWriter.abort(CancellationException("Process session is closed."))
        scope.launch(Dispatchers.Default) {
            try {
                watch.terminate()
                watch.awaitTerminated()
                scriptObservation?.confirmExited()
            } catch (failure: Throwable) {
                if (failure !is CancellationException) {
                    scriptObservation?.recordFailure("windowsPty.closeAwaitTerminated", failure)
                    fail(failure)
                }
            }
        }
    }

    private fun abortPipes() {
        abortingPipes.store(true)
        stoppingInput.store(true)
        input.requestClose()
        output.requestClose()
    }

    private fun fail(failure: Throwable) {
        if (primaryFailure.compareAndSet(null, failure)) {
            sessionJob.cancel(CancellationException("Windows pseudoterminal failed."))
        }
    }

    private suspend fun writeConPtyStdin(text: String) {
        val translated = text.replace("\r\n", "\r").replace("\n", "\r").replace("\b", "\u007f")
        val buffer = Buffer().apply { write(translated.encodeToByteArray()) }
        input.write(buffer, buffer.size)
    }

    private fun handleStdinFailure(failure: Throwable) {
        if (stoppingInput.load()) return
        if (failure is IOException) {
            // An individual stdin send can fail as the child detaches. It
            // must not replace the process's independent native exit status.
            stdinWriter.abort(failure)
        } else {
            fail(failure)
        }
    }

    private suspend fun closeConsole() {
        if (consoleClosed) return
        consoleClosed = true
        closeWindowsConsole(console)
    }
}

private suspend fun NativeProcessExit.awaitTerminated(): Int =
    withTimeoutOrNull(7.seconds) { await() }
        ?: throw ProcessException("Timed out waiting for terminated pseudoterminal process to exit.")

private suspend fun closeWindowsConsole(console: COpaquePointer): Unit =
    withContext(NonCancellable + WindowsPtyClose) {
        val error = kodex_close_windows_pseudo_console(console)
        if (error != 0u) throw ProcessException("Failed to close pseudoterminal pipe handles: error $error.")
    }

private fun closeHandle(handle: COpaquePointer?) {
    if (handle != null && CloseHandle(handle) == 0) {
        throw ProcessException("Failed to close pseudoterminal handle: error ${GetLastError()}.")
    }
}

private fun ptyEnvironment(overrides: Map<String, String>): String? {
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
