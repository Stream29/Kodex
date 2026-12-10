package io.github.stream29.kodex.mcp.stdio

import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpDiagnosticTail
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.argumentsBeforeCommand
import io.github.stream29.kodex.utils.shellclient.default
import io.modelcontextprotocol.kotlin.sdk.client.CoroutineStdioSink
import io.modelcontextprotocol.kotlin.sdk.client.CoroutineStdioSource
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs an MCP server's shell command with raw process pipes, not a terminal.
 *
 * The transport owns the returned raw session; closing it or its delegate
 * requests process termination exactly once. The process client retains its
 * parent ownership. Transport construction failure awaits that exact session's
 * bounded rollback even after caller cancellation, preserving the constructor
 * failure with any cleanup failure suppressed.
 *
 * @throws io.github.stream29.kodex.utils.processclient.ProcessException when
 * the process owner is closed or the platform rejects process creation.
 * @throws kotlinx.coroutines.CancellationException when startup is cancelled.
 */
internal suspend fun ProcessClient.openMcpStdioTransport(
    configuration: McpServerConfiguration.Stdio,
    workingDirectory: Path? = null,
): ProcessOwnedTransport {
    val shell = Shell.default
    val process = start(
        ProcessCommand(
            executable = shell.path.toString(),
            arguments = shell.type.argumentsBeforeCommand(login = false) + configuration.command,
            workingDirectory = workingDirectory ?: requireUserHomeDirectory(),
        ),
    )
    return try {
        ProcessOwnedTransport(
            delegate = StdioClientTransport(
                input = ProcessCoroutineStdioSource(process.stdout),
                output = ProcessCoroutineStdioSink(process.stdin),
            ),
            process = process,
            stderr = process.stderr,
            scope = this,
            knownSecrets = mcpCommandDiagnosticSecrets(configuration.command),
        )
    } catch (failure: Throwable) {
        val cleanup = try {
            withContext(NonCancellable) {
                withTimeout(10.seconds) {
                    // Keep a raw release failure as a value across coroutine
                    // boundaries, rather than recovering/copying it on rethrow.
                    runCatching { process.closeAndJoin() }.exceptionOrNull()
                }
            }
        } catch (cleanup: Throwable) {
            cleanup // Includes the constructor rollback's bounded-wait failure.
        }
        if (cleanup != null && cleanup !== failure && failure.suppressedExceptions.none { it === cleanup }) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private class ProcessCoroutineStdioSource(
    private val delegate: CoroutineRawSource,
) : CoroutineStdioSource {
    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
        delegate.readAtMostTo(sink, byteCount)

    override suspend fun close() {
        delegate.close()
    }
}

private class ProcessCoroutineStdioSink(
    private val delegate: CoroutineRawSink,
) : CoroutineStdioSink {
    override suspend fun write(source: Buffer, byteCount: Long) {
        delegate.write(source, byteCount)
    }

    override suspend fun flush() {
        delegate.flush()
    }

    override suspend fun close() {
        delegate.close()
    }
}

@OptIn(ExperimentalAtomicApi::class)
internal class ProcessOwnedTransport(
    private val delegate: Transport,
    private val process: ProcessSession,
    stderr: CoroutineRawSource,
    scope: CoroutineScope,
    private val knownSecrets: List<String>,
) : Transport {
    private val finalizing = AtomicBoolean(false)
    private val diagnostic = CompletableDeferred<String>()
    private val tail = McpDiagnosticTail()
    private val tailLock = Mutex()
    private val stderrReader = scope.launch {
        try {
            val chunk = Buffer()
            while (true) {
                val count = stderr.readAtMostTo(chunk, 4096)
                if (count < 0) break
                if (count > 0) tailLock.withLock { tail.append(chunk.readByteArray(count.toInt())) }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            tailLock.withLock {
                tail.append("\nReading stderr failed: ${formatMcpDiagnostic(failure, knownSecrets)}".encodeToByteArray())
            }
        }
    }

    init {
        delegate.onClose { scope.launch(start = CoroutineStart.UNDISPATCHED) { closeDiagnostic() } }
    }

    override suspend fun start() {
        delegate.start()
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        delegate.send(message, options)
    }

    override suspend fun close() {
        try {
            delegate.close()
        } finally {
            withContext(NonCancellable) { closeDiagnostic() }
        }
    }

    override fun onClose(block: () -> Unit) {
        delegate.onClose(block)
    }

    override fun onError(block: (Throwable) -> Unit) {
        delegate.onError(block)
    }

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        delegate.onMessage(block)
    }

    internal suspend fun closeDiagnostic(): String {
        if (finalizing.compareAndSet(expectedValue = false, newValue = true)) {
            withContext(NonCancellable) {
                var exit: Result<Int>? = null
                var cleanup: String? = null
                suspend fun awaitExit() {
                    exit = try {
                        Result.success(process.exitCode.await())
                    } catch (cancellation: CancellationException) {
                        if (!process.exitCode.isCancelled) throw cancellation
                        Result.failure(cancellation)
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                }
                try {
                    // On natural EOF, give the independent stderr reader time to catch up
                    // before process.close() invalidates its pipe.
                    val drained = withTimeoutOrNull(250.milliseconds) {
                        awaitExit()
                        stderrReader.join()
                        true
                    }
                    if (exit != null && drained == null) cleanup = "Timed out draining MCP child stderr."
                } finally {
                    try {
                        process.close()
                    } catch (failure: Exception) {
                        val closeFailure = "Closing MCP child failed: ${formatMcpDiagnostic(failure, knownSecrets)}"
                        cleanup = listOfNotNull(cleanup, closeFailure).joinToString("\n")
                    }
                    stderrReader.cancel()
                    if (exit == null) withTimeoutOrNull(250.milliseconds) { awaitExit() }
                    val stderrTail = tailLock.withLock { tail.render(knownSecrets) }
                    diagnostic.complete(
                        listOfNotNull(
                            exit?.fold(
                                onSuccess = { "Process exit code: $it" },
                                onFailure = { "Reading process exit status failed: ${formatMcpDiagnostic(it, knownSecrets)}" },
                            ) ?: "Process exit status not available after transport closure.",
                            stderrTail?.let { "stderr tail:\n$it" },
                            cleanup,
                        ).joinToString("\n"),
                    )
                }
            }
        }
        return diagnostic.await()
    }
}
