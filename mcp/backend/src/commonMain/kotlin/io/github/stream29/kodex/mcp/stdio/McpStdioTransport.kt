package io.github.stream29.kodex.mcp.stdio

import io.github.stream29.kodex.mcp.contract.McpDiagnosticTail
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessSession
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.ProcessRollbackUnconfirmed
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.HostShellClient
import io.github.stream29.kodex.utils.shellclient.resolveDefaultHostCommandShell
import io.modelcontextprotocol.kotlin.sdk.client.CoroutineStdioSink
import io.modelcontextprotocol.kotlin.sdk.client.CoroutineStdioSource
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds

internal data class StdioCloseResult(
    val diagnostic: String,
    val releaseConfirmed: Boolean,
    val cleanupFailure: Throwable? = null,
)

@OptIn(ExperimentalAtomicApi::class)
internal class StdioAttemptState {
    private sealed interface Outcome {
        data class Direct(val result: StdioCloseResult) : Outcome
        data class Owned(val transport: ProcessOwnedTransport) : Outcome
    }

    private val outcome = AtomicReference<Outcome?>(null)

    fun recordStartRejectedClean() {
        outcome.compareAndSet(
            null,
            Outcome.Direct(
                StdioCloseResult(
                    diagnostic = "Process was not acquired or startup rollback completed cleanly.",
                    releaseConfirmed = true,
                ),
            ),
        )
    }

    fun recordStartUnconfirmed(failure: Throwable) {
        outcome.compareAndSet(
            null,
            Outcome.Direct(
                StdioCloseResult(
                    diagnostic = "Process startup rollback could not be confirmed.",
                    releaseConfirmed = false,
                    cleanupFailure = failure,
                ),
            ),
        )
    }

    fun recordConstructorRollback(
        rootExited: Boolean,
        rawReleased: Boolean,
        readerDone: Boolean,
        diagnostic: String,
        cleanupFailure: Throwable?,
    ) {
        val confirmed = rootExited && rawReleased && readerDone
        outcome.compareAndSet(
            null,
            Outcome.Direct(
                StdioCloseResult(
                    diagnostic = diagnostic,
                    releaseConfirmed = confirmed,
                    cleanupFailure = cleanupFailure,
                ),
            ),
        )
    }

    fun recordTransport(transport: ProcessOwnedTransport) {
        outcome.compareAndSet(null, Outcome.Owned(transport))
    }

    suspend fun awaitRelease(): StdioCloseResult? = when (val current = outcome.load()) {
        null -> null
        is Outcome.Direct -> current.result
        is Outcome.Owned -> current.transport.closeAndAwaitResult()
    }
}

internal fun Throwable.hasProcessRollbackUnconfirmed(): Boolean {
    val seen = mutableListOf<Throwable>()
    fun visit(current: Throwable): Boolean {
        if (seen.any { it === current }) return false
        seen += current
        if (current is ProcessRollbackUnconfirmed) return true
        if (current.cause?.let(::visit) == true) return true
        return current.suppressedExceptions.any(::visit)
    }
    return visit(this)
}

internal fun mergeDistinctFailure(primary: Throwable?, next: Throwable?): Throwable? {
    if (next == null) return primary
    if (primary == null) return next
    if (primary === next) return primary
    val target = if (primary is CancellationException) {
        CancellationException(primary.message ?: "MCP operation was cancelled.", primary)
    } else {
        primary
    }
    target.suppressOnce(next)
    return target
}

private fun Throwable.containsByIdentity(target: Throwable): Boolean {
    val seen = mutableListOf<Throwable>()
    fun visit(current: Throwable): Boolean {
        if (current === target) return true
        if (seen.any { it === current }) return false
        seen += current
        if (current.cause?.let(::visit) == true) return true
        return current.suppressedExceptions.any(::visit)
    }
    return visit(this)
}

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && !containsByIdentity(next) && !next.containsByIdentity(this)) {
        addSuppressed(next)
    }
}

/**
 * Runs an MCP server's shell command with raw process pipes, not a terminal.
 *
 * The transport owns the returned raw session; closing it or its delegate
 * drives one non-cancellable teardown that awaits the delegate close (when started),
 * the stderr reader, and the raw session's `closeAndJoin()`. Transport construction
 * failure awaits that exact session's actual rollback even after caller cancellation,
 * recording root exit, raw release, and reader completion directly in [attemptState]
 * and preserving the constructor failure with any distinct cleanup failure suppressed.
 *
 * @throws IllegalArgumentException when the command is blank or the command or working directory contains NUL.
 * @throws io.github.stream29.kodex.utils.processclient.ProcessException when
 * the shell owner is closed or the platform rejects process creation.
 * @throws kotlinx.coroutines.CancellationException when startup is cancelled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun HostShellClient.openMcpStdioTransport(
    configuration: McpServerConfiguration.Stdio,
    workingDirectory: Path? = null,
    attemptState: StdioAttemptState? = null,
): ProcessOwnedTransport {
    val knownSecrets = mcpCommandDiagnosticSecrets(configuration.command)
    val shell = resolveDefaultHostCommandShell()
    val process = try {
        launchShellPipes(
            shell = shell,
            command = configuration.command,
            workingDirectory = workingDirectory ?: requireUserHomeDirectory(),
            login = false,
        )
    } catch (failure: Throwable) {
        if (failure.hasProcessRollbackUnconfirmed()) {
            attemptState?.recordStartUnconfirmed(failure)
        } else {
            attemptState?.recordStartRejectedClean()
        }
        throw failure
    }

    var transport: ProcessOwnedTransport? = null
    return try {
        val owned = ProcessOwnedTransport(
            delegate = StdioClientTransport(
                input = ProcessCoroutineStdioSource(process.stdout),
                output = ProcessCoroutineStdioSink(process.stdin),
            ),
            process = process,
            stderr = process.stderr,
            scope = this,
            knownSecrets = knownSecrets,
        )
        transport = owned
        attemptState?.recordTransport(owned)
        owned.startStderrReader()
        owned
    } catch (failure: Throwable) {
        val owned = transport
        if (owned != null) {
            val closed = owned.closeAndAwaitResult()
            val merged = mergeDistinctFailure(failure, closed.cleanupFailure) ?: failure
            throw merged
        }
        val mergedFailure = withContext(NonCancellable) {
            val rawRelease = runCatching { process.closeAndJoin() }
            val exitSettled = if (process.exitCode.isCompleted) {
                runCatching { process.exitCode.getCompleted() }
            } else {
                null
            }
            val rootExited = exitSettled?.isSuccess == true
            val rawReleased = rawRelease.isSuccess
            var cleanupErr: Throwable? = null
            cleanupErr = mergeDistinctFailure(cleanupErr, rawRelease.exceptionOrNull())
            cleanupErr = mergeDistinctFailure(cleanupErr, exitSettled?.exceptionOrNull())
            val summary = listOfNotNull(
                exitSettled?.fold(
                    onSuccess = { "Process exit code: $it" },
                    onFailure = { "Reading process exit status failed: ${formatMcpDiagnostic(it, knownSecrets)}" },
                ) ?: "Process exit status not available after transport construction failure.",
                rawRelease.exceptionOrNull()?.let {
                    "Closing MCP child failed: ${formatMcpDiagnostic(it, knownSecrets)}"
                },
            ).joinToString("\n")
            val finalFailure = mergeDistinctFailure(failure, cleanupErr) ?: failure
            attemptState?.recordConstructorRollback(
                rootExited = rootExited,
                rawReleased = rawReleased,
                readerDone = true,
                diagnostic = summary,
                cleanupFailure = cleanupErr,
            )
            finalFailure
        }
        throw mergedFailure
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

private sealed interface StderrReadOutcome {
    data object Eof : StderrReadOutcome
    data object Cancelled : StderrReadOutcome
    data object TimedOut : StderrReadOutcome
    data class ReadError(val failure: Throwable) : StderrReadOutcome
}

@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal class ProcessOwnedTransport(
    private val delegate: Transport,
    private val process: ProcessSession,
    private val stderr: CoroutineRawSource,
    private val scope: CoroutineScope,
    private val knownSecrets: List<String>,
) : Transport {
    private val finalizing = AtomicBoolean(false)
    private val isClosing = AtomicBoolean(false)
    private val stateMutex = Mutex()
    private var started = false
    private var startHandoff: CompletableDeferred<Unit>? = null
    private val closeResult = CompletableDeferred<StdioCloseResult>()
    private val externalOnClose = AtomicReference<(() -> Unit)?>(null)

    // Written exclusively by stderrReader; read exclusively by runClose after stderrReader.join().
    private val tail = McpDiagnosticTail()
    private val stderrOutcome = AtomicReference<StderrReadOutcome?>(null)
    private val stderrReaderRef = AtomicReference<Job?>(null)
    private val abnormalWatcherRef = AtomicReference<Job?>(null)
    private val abnormalTeardownReason = AtomicReference<Throwable?>(null)

    init {
        delegate.onClose {
            triggerClose()
            externalOnClose.load()?.invoke()
        }
    }

    @OptIn(NativeProcessAdapterApi::class)
    fun startStderrReader() {
        val managed = process as? NativeManagedProcessSession
        if (managed != null) {
            val watcher = scope.launch {
                val decided = managed.abnormalDecision.await()
                if (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null) {
                    decided.reason?.let { abnormalTeardownReason.compareAndSet(null, it) }
                }
                triggerClose()
            }
            abnormalWatcherRef.store(watcher)
        }
        val job = scope.launch {
            val chunk = Buffer()
            try {
                while (true) {
                    val count = stderr.readAtMostTo(chunk, 4_096)
                    if (count < 0) {
                        stderrOutcome.compareAndSet(null, StderrReadOutcome.Eof)
                        break
                    }
                    if (count > 0) tail.append(chunk.readByteArray(count.toInt()))
                }
            } catch (cancellation: CancellationException) {
                stderrOutcome.compareAndSet(null, StderrReadOutcome.Cancelled)
                throw cancellation
            } catch (failure: Throwable) {
                chunk.clear()
                stderrOutcome.compareAndSet(null, StderrReadOutcome.ReadError(failure))
            }
        }
        stderrReaderRef.store(job)
    }

    override suspend fun start() {
        val handoff = stateMutex.withLock {
            if (isClosing.load()) {
                throw IOException("MCP stdio transport is closed.")
            }
            CompletableDeferred<Unit>().also { startHandoff = it }
        }
        try {
            delegate.start()
            stateMutex.withLock {
                started = true
            }
        } finally {
            stateMutex.withLock {
                handoff.complete(Unit)
                if (startHandoff === handoff) startHandoff = null
            }
        }
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        if (isClosing.load()) {
            throw IOException("MCP stdio transport is closed.")
        }
        if (message is JSONRPCNotification && message.method == Method.Defined.NotificationsCancelled.value) {
            val enqueued = withTimeoutOrNull(250.milliseconds) {
                delegate.send(message, options)
                true
            }
            if (enqueued == null) {
                throw IOException("Timed out enqueueing MCP cancellation notification after 250ms.")
            }
            return
        }
        delegate.send(message, options)
    }

    /**
     * Drives and awaits the single teardown result without throwing secondary cleanup
     * failures back into the SDK, preserving the SDK's own primary error.
     */
    override suspend fun close() {
        closeAndAwaitResult()
    }

    override fun onClose(block: () -> Unit) {
        externalOnClose.store(block)
        if (isClosing.load()) block()
    }

    override fun onError(block: (Throwable) -> Unit) {
        delegate.onError(block)
    }

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
        delegate.onMessage(block)
    }

    internal suspend fun closeDiagnostic(): String = closeAndAwaitResult().diagnostic

    internal suspend fun closeAndAwaitResult(): StdioCloseResult {
        triggerClose()
        return closeResult.await()
    }

    private fun triggerClose() {
        if (!finalizing.compareAndSet(expectedValue = false, newValue = true)) return
        isClosing.store(true)
        scope.launch(start = CoroutineStart.ATOMIC) {
            runClose()
        }
    }

    private suspend fun runClose() {
        var settledResult = StdioCloseResult(
            diagnostic = "MCP stdio transport closure finished without a diagnostic.",
            releaseConfirmed = false,
        )
        try {
            withContext(NonCancellable) {
                val (pendingStart, wasStartedInitially) = stateMutex.withLock {
                    startHandoff to started
                }
                pendingStart?.join()
                val shouldCloseDelegate = wasStartedInitially || stateMutex.withLock { started }

                // Drive delegate shutdown and raw process teardown independently in parallel
                // so a blocked SDK stdin writer never stalls process pipe closure.
                val delegateCloseJob = if (shouldCloseDelegate) {
                    async { runCatching { delegate.close() }.exceptionOrNull() }
                } else {
                    null
                }
                val stdinCloseFailure = runCatching { process.stdin.close() }.exceptionOrNull()
                val reader = stderrReaderRef.load()

                var exitResult: Result<Int>? = null
                val alreadyTimedOut = abnormalTeardownReason.load() != null
                val drained = if (alreadyTimedOut) {
                    null
                } else {
                    withTimeoutOrNull(250.milliseconds) {
                        val exitRes = try {
                            Result.success(process.exitCode.await())
                        } catch (cancellation: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            Result.failure(cancellation)
                        } catch (failure: Throwable) {
                            Result.failure(failure)
                        }
                        exitResult = exitRes
                        if (exitRes.isSuccess) {
                            reader?.join()
                        }
                        true
                    }
                }
                if (reader != null && !reader.isCompleted) {
                    if (drained == null) stderrOutcome.compareAndSet(null, StderrReadOutcome.TimedOut)
                    reader.cancel()
                }

                val rawRelease = runCatching { process.closeAndJoin() }
                abnormalWatcherRef.load()?.let { watcher ->
                    watcher.cancel()
                    watcher.join()
                }
                if (exitResult == null && process.exitCode.isCompleted) {
                    exitResult = runCatching { process.exitCode.getCompleted() }
                }
                reader?.join()
                val delegateError = delegateCloseJob?.await()

                val rootExited = exitResult?.isSuccess == true
                val rawReleased = rawRelease.isSuccess
                val readerDone = reader == null || reader.isCompleted
                val delegateDone = delegateCloseJob == null || delegateCloseJob.isCompleted
                val releaseConfirmed = rootExited && rawReleased && readerDone && delegateDone

                var cleanupFailure: Throwable? = null
                cleanupFailure = mergeDistinctFailure(cleanupFailure, rawRelease.exceptionOrNull())
                cleanupFailure = mergeDistinctFailure(cleanupFailure, exitResult?.exceptionOrNull())
                cleanupFailure = mergeDistinctFailure(cleanupFailure, delegateError)
                cleanupFailure = mergeDistinctFailure(cleanupFailure, stdinCloseFailure)

                val diagnostic = runCatching {
                    val stderrTail = tail.render(knownSecrets)
                    val stderrStatus = when (val outcome = stderrOutcome.load()) {
                        StderrReadOutcome.Eof -> null
                        StderrReadOutcome.Cancelled -> "stderr reader cancelled before EOF."
                        StderrReadOutcome.TimedOut -> "Timed out draining MCP child stderr after 250ms."
                        is StderrReadOutcome.ReadError ->
                            "Reading stderr failed: ${formatMcpDiagnostic(outcome.failure, knownSecrets)}"
                        null -> if (reader != null) "stderr reader ended without explicit EOF." else null
                    }
                    val exitLine = exitResult?.fold(
                        onSuccess = { "Process exit code: $it" },
                        onFailure = { "Reading process exit status failed: ${formatMcpDiagnostic(it, knownSecrets)}" },
                    ) ?: "Process exit status not available after transport closure."
                    val rawLine = rawRelease.exceptionOrNull()?.let {
                        "Closing MCP child failed: ${formatMcpDiagnostic(it, knownSecrets)}"
                    }
                    val delegateLine = delegateError?.let {
                        "Closing MCP protocol transport failed: ${formatMcpDiagnostic(it, knownSecrets)}"
                    }
                    val stdinLine = stdinCloseFailure?.let {
                        "Closing MCP child stdin failed: ${formatMcpDiagnostic(it, knownSecrets)}"
                    }
                    val cleanupLine = cleanupFailure?.takeUnless {
                        it === rawRelease.exceptionOrNull() ||
                            it === exitResult?.exceptionOrNull() ||
                            it === delegateError ||
                            it === stdinCloseFailure
                    }?.let { formatMcpDiagnostic(it, knownSecrets) }
                    val abnormalLine = abnormalTeardownReason.load()?.let {
                        "Process teardown decision: ${formatMcpDiagnostic(it, knownSecrets)}"
                    }
                    listOfNotNull(
                        exitLine,
                        abnormalLine,
                        stderrStatus,
                        stderrTail?.let { "stderr tail:\n$it" },
                        stdinLine,
                        delegateLine,
                        rawLine,
                        cleanupLine,
                    ).joinToString("\n")
                }.getOrElse { renderError ->
                    redactMcpDiagnostic(
                        "Failed rendering MCP close diagnostic: ${renderError::class.simpleName ?: "Throwable"}",
                        knownSecrets,
                    )
                }

                settledResult = StdioCloseResult(
                    diagnostic = diagnostic,
                    releaseConfirmed = releaseConfirmed,
                    cleanupFailure = cleanupFailure,
                )
            }
        } finally {
            closeResult.complete(settledResult)
        }
    }
}
