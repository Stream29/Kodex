@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_create_pipe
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.close
import platform.posix.errno

internal actual class PlatformProcessClient actual constructor(
    scope: CoroutineScope,
) :
    CoroutineScope by scope,
    ProcessClient {

    actual override suspend fun start(command: ProcessCommand): ProcessSession =
        this@PlatformProcessClient.acquireProcessSession(Dispatchers.IO) {
            this@PlatformProcessClient.requireOpen()
            command.startPosixProcess(this@PlatformProcessClient)
        }

    actual override fun close() {
        cancel()
    }
}

private suspend fun ProcessCommand.startPosixProcess(ownerScope: CoroutineScope): ProcessSession {
    val unadopted = mutableListOf<Int>()
    val streams = mutableListOf<NativeProcessStream>()
    var child: NativeProcessExit? = null

    fun pipe(): Pair<Int, Int> = memScoped {
        val descriptors = allocArray<IntVar>(2)
        if (kodex_process_create_pipe(descriptors) != 0) {
            throw ProcessException("Failed to create process pipe: errno $errno.")
        }
        val read = descriptors[0]
        val write = descriptors[1]
        unadopted.add(read)
        unadopted.add(write)
        read to write
    }

    fun adopt(fd: Int): NativeProcessStream =
        adoptNativeProcessStream(fd.toLong(), terminal = false).also {
            unadopted.remove(fd)
            streams.add(it)
        }

    fun closeUnadopted() {
        unadopted.forEach { close(it) }
        unadopted.clear()
    }

    try {
        val (stdinRead, stdinWrite) = pipe()
        val (outputRead, outputWrite) = pipe()
        val (errorRead, errorWrite) = pipe()
        // Initialize the reactor and adopt all parent ends before spawning. The child's
        // ends are distinct open file descriptions and keep their blocking flags.
        val stdin = adopt(stdinWrite)
        val stdout = adopt(outputRead)
        val stderr = adopt(errorRead)
        val exit = memScoped {
            val pid = alloc<IntVar>()
            val processGroup = alloc<IntVar>()
            // C adds argv[0] and the terminator to this counted argument list.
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
                process_group = processGroup.ptr,
                stdin_read = stdinRead,
                stdin_write = stdinWrite,
                output_read = outputRead,
                output_write = outputWrite,
                error_read = errorRead,
                error_write = errorWrite,
                executable = executable,
                arguments = args,
                argument_count = arguments.size.toULong(),
                environment_overrides = overrides,
                environment_override_count = environment.size.toULong(),
                working_directory = workingDirectory.toString(),
            )
            if (result != 0) throw ProcessException("Failed to start process with $executable: error $result.")
            val root = pid.value.toLong()
            watchNativeProcessExit(root, if (processGroup.value != 0) root else 0L)
        }
        child = exit
        closeUnadopted()
        return PosixProcessSession(stdin, stdout, stderr, exit, ownerScope)
    } catch (failure: Throwable) {
        closeUnadopted()
        val cleanup = ProcessCleanup(failure)
        cleanup.attempt { child?.terminate() }
        streams.forEach { cleanup.attempt { it.requestClose() } }
        withContext(NonCancellable) {
            for (stream in streams) cleanup.attempt { stream.close() }
            cleanup.attempt { child?.close() }
        }
        throw failure
    }
}

private class PosixProcessSession(
    private val processStdin: NativeProcessStream,
    private val processStdout: NativeProcessStream,
    private val processStderr: NativeProcessStream,
    private val processExit: NativeProcessExit,
    ownerScope: CoroutineScope,
) : ProcessSession {
    override val stdin: CoroutineRawSink = processStdin
    override val stdout: CoroutineRawSource = processStdout
    override val stderr: CoroutineRawSource = processStderr
    override val exitCode: Deferred<Int>
        field = CompletableDeferred()
    private val closeRequested = CompletableDeferred<Unit>()
    private val releaseResult = CompletableDeferred<Result<Unit>>()

    // This child exists even if cancellation races with session handoff. Its
    // owner cannot finish until pending I/O is invalidated and the child reaped.
    private val lifecycle = ownerScope.launch(start = CoroutineStart.ATOMIC) {
        try {
            publishExit()
            closeRequested.await()
        } finally {
            close()
            withContext(NonCancellable) {
                val cleanup = ProcessCleanup()
                cleanup.attempt { processStdin.close() }
                cleanup.attempt { processStdout.close() }
                cleanup.attempt { processStderr.close() }
                cleanup.attempt { processExit.close() }
                publishExit()
                releaseResult.complete(cleanup.result())
            }
        }
    }

    override fun close() {
        processExit.terminate()
        processStdin.requestClose()
        processStdout.requestClose()
        processStderr.requestClose()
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
            exitCode.complete(processExit.await())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            exitCode.completeExceptionally(failure)
        }
    }
}
