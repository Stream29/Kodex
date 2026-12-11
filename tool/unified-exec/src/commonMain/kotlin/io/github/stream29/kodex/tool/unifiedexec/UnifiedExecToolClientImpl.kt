@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.unifiedexec

import io.github.oshai.kotlinlogging.KotlinLogging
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
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit
import kotlin.time.Instant
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

@OptIn(ExperimentalAtomicApi::class)
public actual class UnifiedExecToolClient internal constructor(
    private val workingDirectoryProvider: suspend () -> Path,
    private val settingsProvider: suspend () -> ShellSettings,
    private val environmentProvider: suspend () -> Map<String, String> = { emptyMap() },
    private val shellClient: ShellClient,
) : UnifiedExecClient {
    private val registryMutex: Mutex = Mutex()
    private val inFlightStarts: AtomicInt = AtomicInt(0)
    private val mutableSessions: MutableStateFlow<Map<EnvironmentTerminalRef, ManagedProcessSession>> =
        MutableStateFlow(emptyMap())

    public actual override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, UnifiedExecProcessSession>> =
        mutableSessions.asStateFlow()

    public actual override val hasActiveResidencyClaim: Boolean
        get() = inFlightStarts.load() > 0 || mutableSessions.value.values.any { it.isAlive }

    public actual override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput {
        arguments.validate()
        val started = TimeSource.Monotonic.markNow()
        val managed = startProcess(arguments)
        return try {
            val read = runUnifiedExecProcessOperation {
                managed.session.awaitInitialOutput(arguments.yieldTimeMillis.normalizedExecYieldTime())
            }
            val wallTime = started.elapsedNow()
            if (read.exitCode != null) {
                removeAndClose(managed)
            }
            read.toOutput(
                terminalId = managed.terminalId.takeIf { read.exitCode == null },
                wallTimeSeconds = wallTime.inWholeNanoseconds / 1_000_000_000.0,
                maxOutputTokens = arguments.maxOutputTokens,
            )
        } catch (error: Throwable) {
            removeAndClose(managed)
            throw error
        }
    }

    public actual override suspend fun spawnTerminal(arguments: SpawnTerminalArguments): SpawnTerminalStart {
        val started = TimeSource.Monotonic.markNow()
        // Keep session metadata compatible with legacy terminal controls. Local sessions do not post mailbox notifications.
        val managed = startProcess(
            ExecCommandArguments(
                command = arguments.cmd,
                name = arguments.name,
                workdir = arguments.workdir,
                shell = arguments.shell,
                yieldTimeMillis = 0L,
                maxOutputTokens = arguments.maxOutputTokens,
            ),
        )
        return try {
            val exitCode = managed.completedExitCode()
            val immediateResult = if (exitCode != null || arguments.timeout == 0L) {
                managed.snapshotFor(exitCode, arguments.maxOutputTokens, timedOut = false) { started.elapsedNow() }
            } else {
                null
            }
            SpawnTerminalStart(managed.terminalId, immediateResult)
        } catch (error: Throwable) {
            removeAndClose(managed)
            throw error
        }
    }

    public actual override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): UnifiedExecOutput? {
        require(maxOutputTokens > 0) { "`max_output_tokens` must be positive." }
        val managed = mutableSessions.value[terminalId] ?: return null
        return managed.snapshotFor(managed.completedExitCode(), maxOutputTokens, timedOut) { Clock.System.now() - startedAt }
    }

    private suspend fun startProcess(arguments: ExecCommandArguments): ManagedProcessSession {
        inFlightStarts.incrementAndFetch()
        return try {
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
                    if (!session.scope.isActive && !session.exitCode.isCompleted) {
                        throw UnifiedExecToolException("Unified exec tool client is closed.")
                    }
                    ManagedProcessSession(
                        terminalId = generateSequence(EnvironmentTerminalRef::random)
                            .first { it !in mutableSessions.value },
                        cwd = shellCommand.workingDirectory,
                        arguments = arguments,
                        session = session,
                    ).also { created ->
                        mutableSessions.update { current -> current + (created.terminalId to created) }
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
    }

    private suspend fun ManagedProcessSession.snapshotFor(
        exitCode: Int?,
        maxOutputTokens: Long,
        timedOut: Boolean,
        elapsed: () -> Duration,
    ): UnifiedExecOutput {
        val output = readOutput().renderedBytes().decodeToString()
        return ProcessSessionOutput(output, exitCode).toOutput(
            terminalId = terminalId,
            wallTimeSeconds = elapsed().coerceAtLeast(Duration.ZERO).toDouble(DurationUnit.SECONDS),
            maxOutputTokens = maxOutputTokens,
            status = if (exitCode == null) TerminalExecutionStatus.Running else TerminalExecutionStatus.Exited,
            timedOut = timedOut,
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
            } catch (failure: Throwable) {
                evictIfSame(managed)
                logger.warn(failure) { "Exit observation failed for terminal ${managed.terminalId}." }
                return@launch
            }
            managed.publishExitCode(code)
            delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
            evictIfSame(managed)
        }

    private fun evictIfSame(managed: ManagedProcessSession) {
        mutableSessions.update { current ->
            if (current[managed.terminalId] === managed) current - managed.terminalId else current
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
    override val terminalId: EnvironmentTerminalRef,
    override val cwd: Path,
    /** The original `exec_command` arguments that started this session. */
    override val arguments: ExecCommandArguments,
    internal val session: ProcessSession,
) : UnifiedExecProcessSession {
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
        throw UnifiedExecToolException(failure.message?.takeIf { it.isNotBlank() } ?: "ProcessException", failure)
    } catch (failure: ClosedSendChannelException) {
        throw ShellStdinClosed(failure.message?.takeIf { it.isNotBlank() } ?: "Process standard input is closed.", failure)
    }

private data class ProcessSessionOutput(
    val output: String,
    val exitCode: Int?,
) {
    fun toOutput(
        terminalId: EnvironmentTerminalRef?,
        wallTimeSeconds: Double,
        maxOutputTokens: Long,
        status: TerminalExecutionStatus? = null,
        timedOut: Boolean = false,
    ): UnifiedExecOutput {
        val truncated = output.truncateUnifiedExecOutputToTokenBudget(maxOutputTokens)
        return UnifiedExecOutput(
            chunkId = nextChunkId(),
            wallTimeSeconds = wallTimeSeconds,
            exitCode = exitCode,
            originalTokenCount = truncated.originalTokenCount,
            output = truncated.text,
            terminalId = terminalId,
            status = status,
            timedOut = timedOut,
        )
    }
}

private suspend fun ManagedProcessSession.completedExitCode(): Int? {
    // The deferred completes only after final output has drained. Check it directly
    // so a completed exit is visible even before the registry watcher resumes.
    val completion = session.exitCode
    return if (completion.isCompleted) runUnifiedExecProcessOperation { completion.await() } else null
}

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
