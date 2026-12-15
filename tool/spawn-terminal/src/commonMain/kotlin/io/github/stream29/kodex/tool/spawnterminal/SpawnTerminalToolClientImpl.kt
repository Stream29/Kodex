@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.spawnterminal

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.utils.shellclient.ProcessException
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.ProcessStdinClosedException
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.shellTypeOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
public actual class SpawnTerminalToolClient internal constructor(
    private val workingDirectoryProvider: suspend () -> Path,
    private val settingsProvider: suspend () -> ShellSettings,
    private val environmentProvider: suspend () -> Map<String, String> = { emptyMap() },
    private val shellClient: ShellClient,
) : SpawnTerminalClient {
    private val registryMutex: Mutex = Mutex()
    private val inFlightStarts: AtomicInt = AtomicInt(0)
    private val mutableSessions: MutableStateFlow<Map<EnvironmentTerminalRef, ManagedProcessSession>> =
        MutableStateFlow(emptyMap())

    public actual override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> =
        mutableSessions.asStateFlow()

    public actual override val hasActiveResidencyClaim: Boolean
        get() = inFlightStarts.load() > 0 || mutableSessions.value.values.any { it.isAlive }

    public actual override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart {
        require(dispatchTicket.isNotBlank()) { "dispatchTicket must not be blank." }
        val started = TimeSource.Monotonic.markNow()
        val managed = startProcess(arguments, terminalId)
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
    ): SpawnTerminalOutput? {
        require(maxOutputTokens > 0) { "`max_output_tokens` must be positive." }
        val managed = mutableSessions.value[terminalId] ?: return null
        return managed.snapshotFor(managed.completedExitCode(), maxOutputTokens, timedOut) { Clock.System.now() - startedAt }
    }

    private suspend fun startProcess(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
    ): ManagedProcessSession {
        inFlightStarts.incrementAndFetch()
        return try {
            val shellCommand = runSpawnTerminalProcessOperation {
                arguments.toShellProcessCommand(
                    defaultWorkingDirectory = workingDirectoryProvider(),
                    defaultShell = settingsProvider().shell,
                    environment = environmentProvider(),
                )
            }
            val session = runSpawnTerminalProcessOperation {
                shellClient.start(shellCommand)
            }
            try {
                registryMutex.withLock {
                    discardInactiveSessions()
                    if (!session.scope.isActive && !session.exitCode.isCompleted) {
                        throw SpawnTerminalToolException("Spawn terminal tool client is closed.")
                    }
                    if (terminalId in mutableSessions.value) {
                        throw SpawnTerminalToolException("Duplicate terminal reference: ${terminalId.value}")
                    }
                    ManagedProcessSession(
                        terminalId = terminalId,
                        cwd = shellCommand.workingDirectory,
                        arguments = arguments,
                        resolvedShell = shellCommand.shell.path.toString(),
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
    ): SpawnTerminalOutput {
        val output = readOutput().renderedBytes().decodeToString()
        return ProcessSessionOutput(output, exitCode).toOutput(
            terminalId = terminalId,
            wallTimeSeconds = elapsed().coerceAtLeast(Duration.ZERO).toDouble(DurationUnit.SECONDS),
            maxOutputTokens = maxOutputTokens,
            status = if (exitCode == null) TerminalExecutionStatus.Running else TerminalExecutionStatus.Exited,
            timedOut = timedOut,
            shell = resolvedShell,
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
            delay(SpawnTerminalCompletedSessionRetentionMillis.milliseconds)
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

public actual fun CoroutineScope.SpawnTerminalToolClient(
    settingsProvider: suspend () -> ShellSettings,
    workingDirectoryProvider: suspend () -> Path,
    environmentProvider: suspend () -> Map<String, String>,
): SpawnTerminalToolClient =
    SpawnTerminalToolClient(
        workingDirectoryProvider = workingDirectoryProvider,
        settingsProvider = settingsProvider,
        environmentProvider = environmentProvider,
        shellClient = defaultSystemShellClient(),
    )

internal class ManagedProcessSession(
    override val terminalId: EnvironmentTerminalRef,
    override val cwd: Path,
    /** The original `spawn_terminal` arguments that started this session. */
    override val arguments: SpawnTerminalArguments,
    internal val resolvedShell: String,
    internal val session: ProcessSession,
) : SpawnTerminalProcessSession {
    internal var retentionJob: Job? = null
    private val mutableExitCode: MutableStateFlow<Int?> = MutableStateFlow(null)
    override val exitCode: StateFlow<Int?> = mutableExitCode.asStateFlow()

    internal fun publishExitCode(code: Int) {
        mutableExitCode.value = code
    }

    override suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice =
        runSpawnTerminalProcessOperation {
            session.stdout.read(offset = offset, limit = limit)
        }

    override suspend fun writeStdin(chars: String, closeInput: Boolean) {
        runSpawnTerminalProcessOperation {
            if (chars.isNotEmpty()) {
                session.writeStdin(chars)
            }
            if (closeInput) {
                session.closeStdin()
            }
        }
    }

    override fun close() {
        session.close()
    }
}

private suspend fun <Result> runSpawnTerminalProcessOperation(block: suspend () -> Result): Result =
    try {
        block()
    } catch (failure: ProcessException) {
        throw SpawnTerminalToolException(failure.message?.takeIf { it.isNotBlank() } ?: "ProcessException", failure)
    } catch (failure: ProcessStdinClosedException) {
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
        shell: String? = null,
    ): SpawnTerminalOutput {
        val truncated = output.truncateSpawnTerminalOutputToTokenBudget(maxOutputTokens)
        return SpawnTerminalOutput(
            chunkId = nextChunkId(),
            wallTimeSeconds = wallTimeSeconds,
            exitCode = exitCode,
            originalTokenCount = truncated.originalTokenCount,
            output = truncated.text,
            terminalId = terminalId,
            status = status,
            timedOut = timedOut,
            shell = shell,
            exitedEventId = terminalId?.let { "terminal:${it.value}:exited" },
        )
    }
}

private suspend fun ManagedProcessSession.completedExitCode(): Int? {
    // The deferred completes only after final output has drained. Check it directly
    // so a completed exit is visible even before the registry watcher resumes.
    val completion = session.exitCode
    return if (completion.isCompleted) runSpawnTerminalProcessOperation { completion.await() } else null
}

private fun SpawnTerminalArguments.toShellProcessCommand(
    defaultWorkingDirectory: Path,
    defaultShell: Shell,
    environment: Map<String, String>,
): ShellProcessCommand =
    ShellProcessCommand(
        command = cmd,
        workingDirectory = workdir
            ?.takeIf(String::isNotEmpty)
            ?.let { value ->
                val requested = Path(value)
                if (requested.isAbsolute) requested else Path(defaultWorkingDirectory, value)
            }
            ?: defaultWorkingDirectory,
        shell = shell?.let { raw ->
            val type = raw.shellTypeOrNull() ?: throw SpawnTerminalToolException("Unsupported shell: '$raw'")
            Shell(type, Path(raw))
        } ?: defaultShell,
        login = true,
        tty = true,
        environment = environment,
    )

private fun nextChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
