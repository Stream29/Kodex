@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.NativeProcessExit
import io.github.stream29.kodex.utils.processclient.NativeProcessStream
import io.github.stream29.kodex.utils.processclient.NativeReadyProcessStream
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.adoptNativeProcessStream
import io.github.stream29.kodex.utils.processclient.watchNativeProcessExit
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_open_shell_pty
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_disable_pty_echo
import io.github.stream29.kodex.utils.shellclient.cinterop.kodex_spawn_pty_shell
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import platform.posix.close
import platform.posix.EACCES
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.strerror
import kotlinx.cinterop.toKString

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    private val processClient = scope.ProcessClient()

    actual suspend fun start(command: RawProcessCommand, markers: ShellMarkers?): ProcessSession =
        this@PlatformShellClient.acquireShellSession(Dispatchers.IO) {
            this@PlatformShellClient.requireOpen()
            if (command.tty) {
                startPosixPtyProcess(
                    command = command,
                    parentScope = this@PlatformShellClient,
                    markers = markers,
                )
            } else {
                startPipeProcess(processClient, command, markers)
            }
        }

    actual override fun close() {
        cancel()
    }
}

private suspend fun startPosixPtyProcess(
    command: RawProcessCommand,
    parentScope: CoroutineScope,
    markers: ShellMarkers?,
): ProcessSession {
    val (master, slave) = memScoped {
        val masterFd = alloc<IntVar>()
        val slaveFd = alloc<IntVar>()
        val result = kodex_open_shell_pty(masterFd.ptr, slaveFd.ptr)
        if (result != 0) throw ProcessException("Failed to open PTY: error $result.")
        masterFd.value to slaveFd.value
    }
    var endpoint: NativeProcessStream? = null
    var exit: NativeProcessExit? = null
    var slaveOpen = true
    try {
        if (markers != null) {
            val result = kodex_disable_pty_echo(slave)
            if (result != 0) throw ProcessException("Failed to disable PTY echo: errno $result.")
        }
        // Adopt before fork so failed reactor setup cannot leave a child to reap.
        val terminal = adoptNativeProcessStream(master.toLong(), terminal = true)
        endpoint = terminal
        val readyTerminal = terminal as NativeReadyProcessStream
        val child = command.environment.withPosixEnvironmentOverrides { environmentOverrides, environmentOverrideCount ->
            memScoped {
                val pid = alloc<IntVar>()
                val args = listOf(command.executable) + command.argv
                val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
                args.forEachIndexed { index, arg -> argv[index] = arg.cstr.getPointer(this) }
                argv[args.size] = null
                val result = kodex_spawn_pty_shell(
                    pid = pid.ptr,
                    master_fd = master,
                    slave_fd = slave,
                    environment_overrides = environmentOverrides,
                    environment_override_count = environmentOverrideCount,
                    working_directory = command.workingDirectory.toString(),
                    argv = argv,
                )
                if (result != 0) {
                    val name = when (result) {
                        ENOENT -> "ENOENT"
                        EACCES -> "EACCES"
                        ENOTDIR -> "ENOTDIR"
                        else -> "errno"
                    }
                    throw ProcessException(
                        "Failed to start ${command.executable} in ${command.workingDirectory}: " +
                            "$name ($result): ${strerror(result)?.toKString()}",
                    )
                }
                val root = pid.value.toLong()
                watchNativeProcessExit(root, root)
            }
        }
        exit = child
        close(slave)
        slaveOpen = false
        return PosixPtySession(readyTerminal, child, parentScope, markers)
    } catch (failure: Throwable) {
        if (slaveOpen) close(slave)
        if (endpoint == null) close(master)
        exit?.terminate()
        withContext(NonCancellable) {
            suppressPtyCleanup(failure) { endpoint?.close() }
            suppressPtyCleanup(failure) { exit?.close() }
        }
        throw failure
    }
}

private inline fun <T> Map<String, String>.withPosixEnvironmentOverrides(
    block: (overrides: CPointer<CPointerVar<ByteVar>>?, count: ULong) -> T,
): T {
    if (isEmpty()) return block(null, 0uL)
    return memScoped {
        val overrides = allocArray<CPointerVar<ByteVar>>(size)
        entries.forEachIndexed { index, (name, value) ->
            val encoded = "$name=$value".encodeToByteArray()
            val entry = allocArray<ByteVar>(encoded.size + 1)
            encoded.forEachIndexed { byteIndex, byte -> entry[byteIndex] = byte }
            entry[encoded.size] = 0
            overrides[index] = entry
        }
        block(overrides, size.toULong())
    }
}

private class PosixPtySession(
    private val terminal: NativeReadyProcessStream,
    private val child: NativeProcessExit,
    parentScope: CoroutineScope,
    private val markers: ShellMarkers?,
) : ProcessSession {
    private val sessionJob = SupervisorJob(parentScope.coroutineContext[Job])
    override val scope: CoroutineScope = CoroutineScope(parentScope.coroutineContext + sessionJob)
    override val stdout: StdoutBuffer
        field = MutableStdoutBuffer(scope)
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    private val terminationRequested = CompletableDeferred<Unit>()
    private val stdinWriter = ProcessStdinWriter(
        scope = scope,
        sessionJob = sessionJob,
        writeChunk = ::writePtyStdin,
        onWriteFailure = ::handleStdinFailure,
    )

    private val cancellationGuard = scope.launch(start = CoroutineStart.ATOMIC) {
        try {
            awaitCancellation()
        } finally {
            releaseAfterSessionEnd()
        }
    }
    private val outputReader = scope.launch { consumeOutput() }

    init {
        scope.launch {
            try {
                val code = child.await()
                // Do not wait for a descendant to close the slave. Keep this
                // same reader alive until it has drained the available tail.
                terminal.finishReadsWithoutWaiting()
                // The child may exit after consuming input but before the reactor
                // delivers the successful write. Closing the master below fails
                // any still-pending write without cancelling a delivered result.
                stdinWriter.markClosed()
                outputReader.join()
                markers?.finish()
                terminal.close()
                child.close()
                stdout.signalTerminal()
                exitCode.complete(code)
                cancellationGuard.cancel()
                sessionJob.complete()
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
        // Closing stdin only stops input admission. Explicit EOT bytes
        // are delivered unchanged to the terminal line discipline.
        stdinWriter.close()
    }

    override fun close() {
        if (exitCode.isCompleted || !terminationRequested.complete(Unit)) return
        child.terminate()
        // Abort just the pending write, not the shared master (output still drains).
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
                val chunk = output.readByteArray(count.toInt())
                if (markers == null) {
                    stdout.append(chunk)
                } else {
                    markers.emit(chunk, stdout)
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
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
            child.terminate()
            terminal.requestClose()
            val primary = runCatching { exitCode.await() }.exceptionOrNull() ?: cancellation
            suppressPtyCleanup(primary) { stdinWriter.abort(cancellation) }
            suppressPtyCleanup(primary) { stdout.abort(cancellation) }
            suppressPtyCleanup(primary) { terminal.close() }
            suppressPtyCleanup(primary) { child.close() }
        }
    }

    private fun processCancellation(cause: Throwable? = null): CancellationException =
        CancellationException(cause?.message ?: "Process session is closed.", cause)
}

private suspend inline fun suppressPtyCleanup(primary: Throwable, action: () -> Unit) {
    try {
        action()
    } catch (failure: Throwable) {
        if (failure !== primary) primary.addSuppressed(failure)
    }
}
