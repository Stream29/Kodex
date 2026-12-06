@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.unifiedexec

import io.github.stream29.kodex.utils.shellclient.ProcessException
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalAtomicApi::class)
public actual class UnifiedExecToolClient internal constructor(
    private val workingDirectoryProvider: suspend () -> Path,
    private val settingsProvider: suspend () -> ShellSettings,
    private val environmentProvider: suspend () -> Map<String, String> = { emptyMap() },
    private val shellClient: ShellClient,
) : UnifiedExecClient {
    private val registryMutex: Mutex = Mutex()
    private val inFlightStarts: AtomicInt = AtomicInt(0)
    private val mutableSessions: MutableStateFlow<Map<Int, ManagedProcessSession>> =
        MutableStateFlow(emptyMap())

    public actual override val activeSessions: StateFlow<Map<Int, UnifiedExecProcessSession>> =
        mutableSessions.asStateFlow()

    public actual override val hasActiveResidencyClaim: Boolean
        get() = inFlightStarts.load() > 0 || mutableSessions.value.values.any { it.isAlive }

    public actual override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput {
        arguments.validate()
        val started = TimeSource.Monotonic.markNow()
        inFlightStarts.incrementAndFetch()
        val managed = try {
            val shellCommand = runUnifiedExecProcessOperation {
                arguments.toShellProcessCommand(
                    defaultWorkingDirectory = workingDirectoryProvider(),
                    defaultShell = settingsProvider().shell,
                    environment = environmentProvider(),
                )
            }
            val session = runUnifiedExecProcessOperation {
                shellClient.start(shellCommand)
            }
            try {
                registryMutex.withLock {
                    discardInactiveSessions()
                    val sessions = mutableSessions.value
                    if (!session.scope.isActive && !session.exitCode.isCompleted) {
                        throw UnifiedExecToolException("Unified exec tool client is closed.")
                    }
                    ManagedProcessSession(
                        sessionId = allocateSessionId(sessions),
                        cwd = shellCommand.workingDirectory,
                        arguments = arguments,
                        session = session,
                    ).also { created ->
                        mutableSessions.update { current -> current + (created.sessionId to created) }
                        created.retentionJob = launchExitWatcher(created)
                    }
                }
            } catch (error: Throwable) {
                session.close()
                throw error
            }
        } finally {
            inFlightStarts.decrementAndFetch()
        }

        return try {
            val read = runUnifiedExecProcessOperation {
                managed.session.awaitInitialOutput(arguments.yieldTimeMillis.normalizedExecYieldTime())
            }
            outputFor(managed, read, started.elapsedNow(), arguments.maxOutputTokens)
        } catch (error: Throwable) {
            removeAndClose(managed)
            throw error
        }
    }

    private suspend fun outputFor(
        managed: ManagedProcessSession,
        read: ProcessSessionOutput,
        wallTime: Duration,
        maxOutputTokens: Long,
    ): UnifiedExecOutput {
        val sessionId = if (read.exitCode == null) {
            managed.sessionId
        } else {
            removeAndClose(managed)
            null
        }
        val truncated = read.output.truncateUnifiedExecOutputToTokenBudget(maxOutputTokens)
        return UnifiedExecOutput(
            chunkId = nextChunkId(),
            wallTimeSeconds = wallTime.inWholeNanoseconds / 1_000_000_000.0,
            exitCode = read.exitCode,
            sessionId = sessionId,
            originalTokenCount = truncated.originalTokenCount,
            output = truncated.text,
            terminalId = managed.terminalId.takeIf { read.exitCode == null },
        )
    }

    private fun launchExitWatcher(managed: ManagedProcessSession): Job =
        shellClient.launch(start = CoroutineStart.UNDISPATCHED) {
            val code = try {
                managed.session.exitCode.await()
            } catch (cancellation: CancellationException) {
                if (!shellClient.isActive) {
                    evictIfSame(managed)
                }
                throw cancellation
            } catch (_: Throwable) {
                evictIfSame(managed)
                return@launch
            }
            managed.publishExitCode(code)
            delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
            evictIfSame(managed)
        }

    private fun evictIfSame(managed: ManagedProcessSession) {
        mutableSessions.update { current ->
            if (current[managed.sessionId] === managed) current - managed.sessionId else current
        }
    }

    private suspend fun removeAndClose(managed: ManagedProcessSession) {
        managed.retentionJob?.cancel()
        registryMutex.withLock {
            evictIfSame(managed)
        }
        managed.session.close()
    }

    public actual override fun close() {
        mutableSessions.value = emptyMap()
        shellClient.close()
    }

    private fun discardInactiveSessions() {
        mutableSessions.update { current ->
            current.filterValues { managed ->
                managed.session.scope.isActive || managed.session.exitCode.isCompleted
            }
        }
    }

    private fun allocateSessionId(sessions: Map<Int, ManagedProcessSession>): Int {
        repeat(Int.MAX_VALUE) {
            val candidate = Random.nextInt(Int.MAX_VALUE) + 1
            if (candidate !in sessions) return candidate
        }
        throw UnifiedExecToolException("No process session identifiers are available.")
    }
}

public actual fun CoroutineScope.UnifiedExecToolClient(
    settingsProvider: suspend () -> ShellSettings,
    workingDirectoryProvider: suspend () -> Path,
    environmentProvider: suspend () -> Map<String, String>,
): UnifiedExecToolClient =
    UnifiedExecToolClient(
        workingDirectoryProvider = workingDirectoryProvider,
        settingsProvider = settingsProvider,
        environmentProvider = environmentProvider,
        shellClient = defaultSystemShellClient(),
    )

internal class ManagedProcessSession(
    override val sessionId: Int,
    override val cwd: Path,
    /** The original `exec_command` arguments that started this session. */
    override val arguments: ExecCommandArguments,
    internal val session: ProcessSession,
) : UnifiedExecProcessSession {
    @OptIn(ExperimentalUuidApi::class)
    override val registrationNonce: String = Uuid.random().toString()
    @OptIn(ExperimentalUuidApi::class)
    override val terminalId: EnvironmentTerminalRef = EnvironmentTerminalRef(
        Base64.UrlSafe.encode(Uuid.random().toByteArray()).trimEnd('='),
    )
    internal var retentionJob: Job? = null
    private val mutableExitCode: MutableStateFlow<Int?> = MutableStateFlow(null)
    override val exitCode: StateFlow<Int?> = mutableExitCode.asStateFlow()

    internal fun publishExitCode(code: Int) {
        mutableExitCode.value = code
    }

    override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice =
        runUnifiedExecProcessOperation {
            session.stdout.read(offset = offset, limit = limit)
        }

    override suspend fun writeStdin(chars: String, closeInput: Boolean) {
        runUnifiedExecProcessOperation {
            if (chars.isNotEmpty()) {
                session.stdin.send(chars)
            }
            if (closeInput) {
                session.stdin.close()
            }
        }
    }

    override fun close() {
        session.close()
    }
}

private suspend fun <Result> runUnifiedExecProcessOperation(block: suspend () -> Result): Result =
    try {
        block()
    } catch (failure: ProcessException) {
        throw UnifiedExecToolException(failure.message ?: "Local process operation failed.")
    } catch (failure: ClosedSendChannelException) {
        throw ShellStdinClosed(failure.message ?: "Process standard input is closed.")
    }

private data class ProcessSessionOutput(
    val output: String,
    val exitCode: Int?,
)

private suspend fun ProcessSession.awaitInitialOutput(yieldTime: Duration): ProcessSessionOutput {
    // ShellClient keeps collecting bounded output and flushes it before completing
    // exitCode. Output arrival alone must not end the tool's yield window.
    val completedExitCode = withTimeoutOrNull(yieldTime) { exitCode.await() }
    val output = stdout.read(offset = 0uL, limit = UInt.MAX_VALUE).renderedBytes().decodeToString()
    return ProcessSessionOutput(output = output, exitCode = completedExitCode)
}

private fun ExecCommandArguments.validate() {
    if (command.isBlank()) throw UnifiedExecToolException("`cmd` must not be blank.")
    if (yieldTimeMillis < 0) throw UnifiedExecToolException("`yield_time_ms` must not be negative.")
    if (maxOutputTokens < 0) throw UnifiedExecToolException("`max_output_tokens` must not be negative.")
}

private fun ExecCommandArguments.toShellProcessCommand(
    defaultWorkingDirectory: Path,
    defaultShell: Shell,
    environment: Map<String, String>,
): ShellProcessCommand =
    ShellProcessCommand(
        command = command,
        workingDirectory = workdir
            ?.takeIf(String::isNotEmpty)
            ?.let { value ->
                val requested = Path(value)
                if (requested.isAbsolute) requested else Path(defaultWorkingDirectory, value)
            }
            ?: defaultWorkingDirectory,
        shell = shell ?: defaultShell,
        login = true,
        tty = true,
        environment = environment,
    )

private fun Long.normalizedExecYieldTime(): Duration =
    normalizedExecYieldTimeMillis(this, execCommandHostPlatform).milliseconds

internal fun normalizedExecYieldTimeMillis(
    requestedMillis: Long,
    platform: ExecCommandHostPlatform,
): Long =
    requestedMillis.coerceIn(
        minimumValue = if (platform == ExecCommandHostPlatform.Windows) {
            UnifiedExecWindowsMinimumYieldTimeMillis
        } else {
            UnifiedExecMinimumYieldTimeMillis
        },
        maximumValue = UnifiedExecMaximumYieldTimeMillis,
    )

private fun nextChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
