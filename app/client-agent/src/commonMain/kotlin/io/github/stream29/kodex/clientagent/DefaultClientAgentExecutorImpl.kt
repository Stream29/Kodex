@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.tool.applypatch.ApplyPatchToolClient
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.ProcessStdinClosedException
import io.github.stream29.kodex.utils.shellclient.RawProcessCommand
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.default
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class ClientAgentToolException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

public actual class DefaultClientAgentExecutor internal constructor(
    parentScope: CoroutineScope,
    private val osPlatform: OsPlatform,
    userContextRoots: List<Path>?,
    userHomeOverride: Path?,
    defaultWorkingDirectory: Path?,
    private val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    openFile: suspend (Path) -> EnvironmentOperationResult.LocalFileOpened = { openFileOnHost(osPlatform, it) },
    private val terminalReportHeartbeatMillis: Long = io.github.stream29.kodex.env.protocol.DefaultTerminalReportHeartbeatMillis,
) : ClientAgentExecutor {
    private val ownerScope: CoroutineScope = parentScope.supervisorChildScope()
    private val shellClient: ShellClient = ownerScope.ShellClient()
    private val pathResolver: ClientAgentPathResolver = ClientAgentPathResolver(
        osPlatform = osPlatform,
        fileSystem = fileSystem,
        userHomeOverride = userHomeOverride,
        defaultWorkingDirectory = defaultWorkingDirectory,
    )
    private val contextScanner: ClientAgentContextScanner = ClientAgentContextScanner(
        pathResolver = pathResolver,
        userContextRoots = userContextRoots,
    )
    private val fileOperations = ClientAgentFileOperations(pathResolver, {
        checkNotNull(fileTransferClient) { "File transfer requires an active daemon HTTP transport." }
    }, openFile)

    @Volatile
    private var fileTransferClient: ClientAgentFileTransferClient? = null

    private val processMutex: Mutex = Mutex()
    private val inFlightCallProcesses: MutableMap<ExecutionCallId, ProcessSession> = linkedMapOf()
    private val activeTerminals: MutableMap<EnvironmentTerminalRef, ManagedTerminal> = linkedMapOf()

    @Volatile
    private var terminalReportTransport: TerminalReportTransport? = null

    internal fun bindTerminalReportTransport(transport: TerminalReportTransport?) {
        terminalReportTransport = transport
    }

    public actual override fun attachTerminalReportHttpClient(
        httpClient: HttpClient,
        backendHttpBaseUrl: String,
        token: String,
    ) {
        fileTransferClient = ClientAgentFileTransferClient(httpClient, backendHttpBaseUrl, token)
        bindTerminalReportTransport(
            HttpTerminalReportTransport(
                httpClient = httpClient,
                httpBaseUrl = backendHttpBaseUrl,
                token = token,
            ),
        )
    }

    public actual override val supportsHostBridges: Boolean get() = true

    public actual override fun hostUserHomeDirectory(): Path? = pathResolver.effectiveUserHomePhysical()

    internal suspend fun activeTerminalCount(): Int = processMutex.withLock { activeTerminals.size }

    public actual override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult = when (operation) {
        is EnvironmentOperation.SpawnTerminal -> executeSpawnTerminal(operation, injectedEnv)
        is EnvironmentOperation.WriteTerminal -> executeWriteTerminal(operation)
        is EnvironmentOperation.KillTerminal -> executeKillTerminal(operation)
        is EnvironmentOperation.RunOneShotCommand -> executeRunOneShotCommand(callId, operation)
        is EnvironmentOperation.ProbeShells -> handleProbeShells()
        is EnvironmentOperation.ApplyPatch -> executeApplyPatch(operation)
        is EnvironmentOperation.StatFile -> fileOperations.stat(operation)
        is EnvironmentOperation.ListDirectory -> fileOperations.list(operation)
        is EnvironmentOperation.ReadFile -> fileOperations.read(operation)
        is EnvironmentOperation.WriteFile -> fileOperations.write(operation)
        is EnvironmentOperation.CreateDirectory -> fileOperations.createDirectory(operation)
        is EnvironmentOperation.MoveFile -> fileOperations.move(operation)
        is EnvironmentOperation.DeleteFile -> fileOperations.delete(operation)
        is EnvironmentOperation.OpenFileLocally -> fileOperations.open(operation)
        is EnvironmentOperation.ScanEnvironmentContext -> contextScanner.scanEnvironmentContext(
            workingDirectory = operation.workingDirectory,
            sources = operation.sources,
        )
        is EnvironmentOperation.InvokeEnvironmentHook -> executeEnvironmentHook(callId, operation, injectedEnv)
        is EnvironmentOperation.McpCallTool,
        is EnvironmentOperation.McpReconnect,
        -> error("Stdio MCP requires an active control session.")
    }

    public actual override suspend fun cancelCall(callId: ExecutionCallId) {
        val process = processMutex.withLock { inFlightCallProcesses.remove(callId) } ?: return
        terminateAndAwaitProcess(process)
    }

    /**
     * Cancels transient in-flight call processes (hooks, one-shot probes) on WebSocket disconnect
     * while leaving running remote terminals alive so they continue reporting over HTTP.
     */
    public actual override suspend fun cancelInFlightCalls() {
        val processesToTerminate = processMutex.withLock {
            inFlightCallProcesses.values.toList().also { inFlightCallProcesses.clear() }
        }
        for (process in processesToTerminate) {
            terminateAndAwaitProcess(process)
        }
    }

    public actual override suspend fun cleanupDisconnected() {
        val processesToTerminate = mutableListOf<ProcessSession>()
        val terminalsToCleanup = mutableListOf<ManagedTerminal>()
        processMutex.withLock {
            processesToTerminate += inFlightCallProcesses.values
            inFlightCallProcesses.clear()
            terminalsToCleanup += activeTerminals.values
            activeTerminals.clear()
        }
        for (terminal in terminalsToCleanup) {
            terminal.killed = true
            terminal.stdinClosed = true
            terminal.readyGate.completeExceptionally(CancellationException("Client agent disconnected"))
            terminal.readyWatcherJob?.cancel()
            terminal.reporterJob?.cancel()
            processesToTerminate += terminal.process
        }
        val unique = linkedSetOf<ProcessSession>()
        unique += processesToTerminate
        for (process in unique) {
            terminateAndAwaitProcess(process)
        }
    }

    public actual override fun close() {
        try {
            shellClient.close()
        } finally {
            ownerScope.cancel()
        }
    }

    private suspend fun executeSpawnTerminal(
        operation: EnvironmentOperation.SpawnTerminal,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult.SpawnTerminalStarted {
        require(operation.command.isNotBlank()) { "SpawnTerminal.command must not be blank" }

        val resolvedWorkdir = try {
            pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalArgumentException(
                "Command was not executed: ${failure.message ?: "working directory could not be resolved"}",
                failure,
            )
        }

        val effectiveShellSpec = if (operation.shellSpec.baseLogin == null) {
            operation.shellSpec.copy(baseLogin = operation.login)
        } else {
            operation.shellSpec
        }

        // 0-hop Direct uses Layer 0 direct exec; 1+-hop Derived synchronously starts Layer 0 root process
        // (failing fast on missing cwd / ENOENT) and runs Layer 1/2 handshake asynchronously.
        val process = shellClient.launchShellCommand(
            shell = effectiveShellSpec,
            command = operation.command,
            workingDirectory = resolvedWorkdir.physical,
            environment = injectedEnv,
            tty = operation.tty,
        )

        val readyGate = CompletableDeferred<Unit>()
        val managed = ManagedTerminal(
            terminalId = operation.terminalId,
            process = process,
            readyGate = readyGate,
        )

        val duplicate = processMutex.withLock {
            if (operation.terminalId in activeTerminals) {
                true
            } else {
                activeTerminals[operation.terminalId] = managed
                false
            }
        }
        if (duplicate) {
            terminateAndAwaitProcess(process, context = "duplicate terminal ${operation.terminalId}")
            throw ClientAgentToolException(
                code = "DUPLICATE_TERMINAL",
                message = "Terminal ${operation.terminalId.value} is already running on this environment",
            )
        }

        if (effectiveShellSpec.hops.isEmpty()) {
            readyGate.complete(Unit)
        } else {
            managed.readyWatcherJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    process.awaitReady()
                    readyGate.complete(Unit)
                } catch (cancelled: CancellationException) {
                    readyGate.completeExceptionally(cancelled)
                    throw cancelled
                } catch (failure: Exception) {
                    managed.startupFailure = failure.safeClientAgentCause()
                    readyGate.completeExceptionally(failure)
                }
            }
        }

        val transport = terminalReportTransport
        managed.reporterJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (transport != null) {
                    runTerminalReportLoop(
                        terminalId = managed.terminalId,
                        process = process,
                        transport = transport,
                        startupFailureProvider = { managed.startupFailure },
                        awaitStartupSettled = {
                            try {
                                managed.readyGate.await()
                            } catch (cancelled: CancellationException) {
                                currentCoroutineContext().ensureActive()
                            } catch (_: Exception) {
                                // Startup failure is reported via startupFailureProvider.
                            }
                        },
                        isKilled = { managed.killed },
                        onGone = { killManagedTerminal(managed, fromReporter = true) },
                        heartbeatMillis = terminalReportHeartbeatMillis,
                    )
                } else {
                    try {
                        process.exitCode.await()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Ignore exit await failure when reporter transport is absent.
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    managed.stdinClosed = true
                    managed.readyGate.completeExceptionally(CancellationException("Terminal ${managed.terminalId.value} exited"))
                    managed.readyWatcherJob?.cancel()
                    evictTerminalIfSame(managed)
                }
            }
        }

        return EnvironmentOperationResult.SpawnTerminalStarted
    }

    private suspend fun executeWriteTerminal(
        operation: EnvironmentOperation.WriteTerminal,
    ): EnvironmentOperationResult.WriteTerminalAccepted {
        val managed = processMutex.withLock { activeTerminals[operation.terminalId] }
            ?: throw ClientAgentToolException(
                code = "SHELL_NOT_REGISTERED",
                message = "Terminal ${operation.terminalId.value} does not exist or has exited",
            )
        managed.ensureStdinOpen()
        var writeStarted = false
        try {
            managed.stdinMutex.withLock {
                managed.ensureStdinOpen()
                managed.readyGate.await()
                managed.ensureStdinOpen()
                if (operation.chars.isNotEmpty()) {
                    writeStarted = true
                    managed.process.writeStdin(operation.chars)
                }
                if (operation.closeInput) {
                    managed.stdinClosed = true
                    managed.process.closeStdin()
                }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (writeStarted) {
                throw ClientAgentToolException(
                    code = "SHELL_STDIN_INTERRUPTED",
                    message = "Terminal ${operation.terminalId.value} standard input write was interrupted; partial bytes may have been written",
                    cause = cancelled,
                )
            }
            if (managed.isStdinUnavailable()) {
                throw managed.stdinClosedException(cancelled)
            }
            throw ClientAgentToolException(
                code = "SHELL_STDIN_INTERRUPTED",
                message = "Terminal ${operation.terminalId.value} standard input write was interrupted before completion",
                cause = cancelled,
            )
        } catch (closed: ProcessStdinClosedException) {
            managed.stdinClosed = true
            throw managed.stdinClosedException(closed)
        } catch (failure: ClientAgentToolException) {
            throw failure
        } catch (failure: Exception) {
            if (!writeStarted && managed.isStdinUnavailable()) {
                throw managed.stdinClosedException(failure)
            }
            throw ClientAgentToolException(
                code = "SHELL_STDIN_INTERRUPTED",
                message = if (writeStarted) {
                    "Terminal ${operation.terminalId.value} standard input write failed (${failure.safeClientAgentCause()}); partial bytes may have been written"
                } else {
                    "Terminal ${operation.terminalId.value} standard input write failed (${failure.safeClientAgentCause()})"
                },
                cause = failure,
            )
        }
        return EnvironmentOperationResult.WriteTerminalAccepted
    }

    private suspend fun executeKillTerminal(
        operation: EnvironmentOperation.KillTerminal,
    ): EnvironmentOperationResult.KillTerminalAccepted {
        val managed = processMutex.withLock { activeTerminals.remove(operation.terminalId) }
        if (managed != null) {
            killManagedTerminal(managed, fromReporter = false)
        }
        return EnvironmentOperationResult.KillTerminalAccepted
    }

    private suspend fun killManagedTerminal(managed: ManagedTerminal, fromReporter: Boolean) {
        withContext(NonCancellable) {
            managed.killed = true
            managed.stdinClosed = true
            managed.readyGate.completeExceptionally(CancellationException("Terminal ${managed.terminalId.value} was killed"))
            managed.readyWatcherJob?.cancel()
            if (!fromReporter) {
                managed.reporterJob?.cancel()
            }
            evictTerminalIfSame(managed)
            terminateAndAwaitProcess(managed.process, context = "terminal ${managed.terminalId.value}")
        }
    }

    private suspend fun evictTerminalIfSame(managed: ManagedTerminal) {
        processMutex.withLock {
            if (activeTerminals[managed.terminalId] === managed) {
                activeTerminals.remove(managed.terminalId)
            }
        }
    }

    private suspend fun executeRunOneShotCommand(
        callId: ExecutionCallId,
        operation: EnvironmentOperation.RunOneShotCommand,
    ): EnvironmentOperationResult.OneShotCommandOutput {
        require(operation.executable.isNotBlank()) { "RunOneShotCommand.executable must not be blank" }
        require(operation.timeoutMillis > 0L) { "RunOneShotCommand.timeoutMillis must be positive: ${operation.timeoutMillis}" }
        require(operation.maxOutputBytes > 0) { "RunOneShotCommand.maxOutputBytes must be positive: ${operation.maxOutputBytes}" }

        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        val process = shellClient.start(
            RawProcessCommand(
                executable = operation.executable,
                argv = operation.arguments,
                workingDirectory = resolvedWorkdir.physical,
                environment = OneShotScrubbedEnv,
                tty = false,
            ),
        )
        var registeredInFlight = false
        try {
            processMutex.withLock {
                inFlightCallProcesses[callId] = process
                registeredInFlight = true
            }
            runCatching { process.closeStdin() }

            var timedOut = false
            val exitCode = withTimeoutOrNull(operation.timeoutMillis.milliseconds) {
                readExitCode(process, "one-shot command '${operation.executable}'")
            } ?: run {
                timedOut = true
                terminateAndAwaitProcess(process, context = "one-shot command '${operation.executable}'")
                null
            }

            val slice = process.stdout.read(offset = 0uL, limit = operation.maxOutputBytes.toUInt())
            val rawBytes = if (slice.omittedByteCount > 0uL) {
                slice.renderedBytes()
            } else if (slice.tail.isEmpty()) {
                slice.head
            } else {
                slice.head + slice.tail
            }
            val outputTruncated = slice.omittedByteCount > 0uL ||
                slice.totalByteCount > operation.maxOutputBytes.toULong() ||
                rawBytes.size > operation.maxOutputBytes
            val boundedBytes = if (rawBytes.size > operation.maxOutputBytes) {
                rawBytes.copyOf(operation.maxOutputBytes)
            } else {
                rawBytes
            }
            return EnvironmentOperationResult.OneShotCommandOutput(
                exitCode = exitCode,
                output = boundedBytes.decodeToString(),
                timedOut = timedOut,
                outputTruncated = outputTruncated,
            )
        } finally {
            withContext(NonCancellable) {
                if (registeredInFlight) {
                    processMutex.withLock {
                        if (inFlightCallProcesses[callId] === process) {
                            inFlightCallProcesses.remove(callId)
                        }
                    }
                }
                if (!process.exitCode.isCompleted) {
                    terminateAndAwaitProcess(process, context = "one-shot command '${operation.executable}'")
                }
            }
        }
    }

    private suspend fun executeApplyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): EnvironmentOperationResult.PatchApplied {
        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        val parsed = operation.patch.parsePatch()
        val client = ApplyPatchToolClient(
            workingDirectoryProvider = { resolvedWorkdir.physical },
            fileSystem = fileSystem,
        )
        val result = client.apply(parsed)
        val affected = result.affectedPaths.added + result.affectedPaths.modified + result.affectedPaths.deleted
        val summary = buildString {
            append("Applied patch: ")
            append(result.affectedPaths.added.size).append(" added, ")
            append(result.affectedPaths.modified.size).append(" modified, ")
            append(result.affectedPaths.deleted.size).append(" deleted")
        }
        return EnvironmentOperationResult.PatchApplied(
            summary = summary,
            affectedFiles = affected,
        )
    }

    private suspend fun executeEnvironmentHook(
        callId: ExecutionCallId,
        operation: EnvironmentOperation.InvokeEnvironmentHook,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult.HookInvoked {
        require(operation.command.isNotBlank()) { "InvokeEnvironmentHook.command must not be blank" }
        val workingDirectory = pathResolver.defaultWorkingDirectoryPhysical()
        var process: ProcessSession? = null
        return try {
            val exitCode = withTimeout(EnvironmentHookTimeout) {
                val started = shellClient.start(
                    ShellProcessCommand(
                        command = operation.command,
                        workingDirectory = workingDirectory,
                        shell = Shell.default,
                        login = false,
                        tty = false,
                        environment = injectedEnv,
                    ),
                )
                process = started
                processMutex.withLock {
                    inFlightCallProcesses[callId] = started
                }
                started.writeStdin(operation.payloadJson)
                started.closeStdin()
                started.exitCode.await()
            }
            EnvironmentOperationResult.HookInvoked(exitCode = exitCode)
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException(
                "Environment hook '${operation.hookName}' timed out after ${EnvironmentHookTimeout.inWholeSeconds}s",
                timeout,
            )
        } finally {
            withContext(NonCancellable) {
                val started = process
                if (started != null) {
                    processMutex.withLock {
                        if (inFlightCallProcesses[callId] === started) {
                            inFlightCallProcesses.remove(callId)
                        }
                    }
                    terminateAndAwaitProcess(started)
                }
            }
        }
    }

    private suspend fun readExitCode(process: ProcessSession, context: String): Int = try {
        process.exitCode.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Could not read exit code for $context", cancelled)
    } catch (failure: Exception) {
        throw IllegalStateException("Could not read exit code for $context", failure)
    }

    private suspend fun terminateAndAwaitProcess(
        process: ProcessSession,
        context: String = "shell process",
        reportFailureToCaller: Boolean = false,
    ): Int? {
        val closeFailure = try {
            process.close()
            null
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            IllegalStateException("Could not close $context", failure)
        }
        val exitCode = try {
            withTimeoutOrNull(ProcessShutdownWaitMillis) { readExitCode(process, context) }
                ?: error("Timed out waiting ${ProcessShutdownWaitMillis}ms for $context to exit")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            closeFailure?.let { ExecutorLogger.warn { it.safeClientAgentCause() } }
            if (reportFailureToCaller) throw failure
            ExecutorLogger.warn { failure.safeClientAgentCause() }
            return null
        }
        if (closeFailure != null) {
            if (reportFailureToCaller) throw closeFailure
            ExecutorLogger.warn { closeFailure.safeClientAgentCause() }
        }
        return exitCode
    }
}

public actual fun CoroutineScope.DefaultClientAgentExecutor(
    osPlatform: OsPlatform,
    userContextRoots: List<Path>?,
    userHomeOverride: Path?,
    defaultWorkingDirectory: Path?,
    fileSystem: CoroutineFileSystem,
): DefaultClientAgentExecutor = DefaultClientAgentExecutor(
    parentScope = this,
    osPlatform = osPlatform,
    userContextRoots = userContextRoots,
    userHomeOverride = userHomeOverride,
    defaultWorkingDirectory = defaultWorkingDirectory,
    fileSystem = fileSystem,
)

private class ManagedTerminal(
    val terminalId: EnvironmentTerminalRef,
    val process: ProcessSession,
    val readyGate: CompletableDeferred<Unit>,
) {
    val stdinMutex: Mutex = Mutex()

    @Volatile
    var killed: Boolean = false

    @Volatile
    var stdinClosed: Boolean = false

    @Volatile
    var startupFailure: String? = null

    var readyWatcherJob: Job? = null
    var reporterJob: Job? = null

    fun isStdinUnavailable(): Boolean = killed || stdinClosed || process.exitCode.isCompleted

    fun ensureStdinOpen() {
        if (isStdinUnavailable()) throw stdinClosedException()
    }

    fun stdinClosedException(cause: Throwable? = null): ClientAgentToolException =
        ClientAgentToolException(
            code = "SHELL_STDIN_CLOSED",
            message = "Terminal ${terminalId.value} standard input is closed",
            cause = cause,
        )
}

private val EnvironmentHookTimeout = 10.seconds
private val ExecutorLogger = KotlinLogging.logger {}
private const val ProcessShutdownWaitMillis: Long = 3_000L
private val OneShotScrubbedEnv: Map<String, String> = mapOf(
    "KODEX_BACKEND_TOKEN" to "",
    "KODEX_AGENT_TOKEN" to "",
    "KODEX_AGENT_ID" to "",
    "KODEX_INVOCATION_ID" to "",
    "KODEX_BACKEND_URL" to "",
)
