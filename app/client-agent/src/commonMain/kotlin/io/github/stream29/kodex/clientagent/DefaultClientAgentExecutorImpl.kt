@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.tool.applypatch.ApplyPatchToolClient
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.images.detectRawMediaMimeType
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.ProcessSession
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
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
import kotlin.io.encoding.Base64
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
    virtualRootDirectory: Path?,
    private val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    openWorkspaceFile: (suspend (Path) -> EnvironmentOperationResult.LocalFileOpened)? = null,
    private val terminalReportHeartbeatMillis: Long = io.github.stream29.kodex.env.protocol.DefaultTerminalReportHeartbeatMillis,
) : ClientAgentExecutor {
    private val ownerScope: CoroutineScope = parentScope.supervisorChildScope()
    private val shellClient: ShellClient = ownerScope.ShellClient()
    private val pathResolver: ClientAgentPathResolver = ClientAgentPathResolver(
        osPlatform = osPlatform,
        fileSystem = fileSystem,
        userHomeOverride = userHomeOverride,
        defaultWorkingDirectory = defaultWorkingDirectory,
        virtualRootDirectory = virtualRootDirectory,
    )
    private val contextScanner: ClientAgentContextScanner = ClientAgentContextScanner(
        pathResolver = pathResolver,
        userContextRoots = userContextRoots,
        virtualRootDirectory = virtualRootDirectory,
    )
    private val workspaceFiles = ClientAgentWorkspaceFiles(pathResolver, openWorkspaceFile)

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
        bindTerminalReportTransport(
            HttpTerminalReportTransport(
                httpClient = httpClient,
                httpBaseUrl = backendHttpBaseUrl,
                token = token,
            ),
        )
    }

    internal fun createStdioMcpHost(
        daemonScope: CoroutineScope,
        environmentId: EnvironmentId,
    ): ClientAgentStdioMcpHost =
        ClientAgentStdioMcpHost(daemonScope, environmentId, pathResolver.effectiveUserHomePhysical())

    internal suspend fun activeTerminalCount(): Int = processMutex.withLock { activeTerminals.size }

    public actual override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult = execute(callId, agentId, operation, injectedEnv, mcpHost = null)

    internal suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
        mcpHost: ClientAgentStdioMcpHost?,
    ): EnvironmentOperationResult = when (operation) {
        is EnvironmentOperation.SpawnTerminal -> executeSpawnTerminal(operation, injectedEnv)
        is EnvironmentOperation.WriteTerminal -> executeWriteTerminal(operation)
        is EnvironmentOperation.KillTerminal -> executeKillTerminal(operation)
        is EnvironmentOperation.RunOneShotCommand -> executeRunOneShotCommand(callId, operation)
        is EnvironmentOperation.ProbeShells -> handleProbeShells()
        is EnvironmentOperation.ApplyPatch -> executeApplyPatch(operation)
        is EnvironmentOperation.ReadMedia -> executeReadMedia(operation)
        is EnvironmentOperation.ValidateDirectory -> pathResolver.validateDirectory(operation.path)
        is EnvironmentOperation.ListDirectories -> pathResolver.listDirectories(operation.path)
        is EnvironmentOperation.ListWorkspaceEntries -> workspaceFiles.list(operation)
        is EnvironmentOperation.ReadWorkspaceFile -> workspaceFiles.read(operation)
        is EnvironmentOperation.OpenWorkspaceFileLocally -> workspaceFiles.open(operation)
        is EnvironmentOperation.ScanEnvironmentContext -> contextScanner.scanEnvironmentContext(
            workingDirectory = operation.workingDirectory,
            sources = operation.sources,
        )
        is EnvironmentOperation.InvokeEnvironmentHook -> executeEnvironmentHook(callId, operation, injectedEnv)
        is EnvironmentOperation.McpCallTool -> {
            checkNotNull(mcpHost) { "Stdio MCP requires an active control session." }
            mcpHost.withClient(operation.serverName) { client ->
                val state = client.state.value
                check(state == McpClientState.Healthy) {
                    "Stdio MCP server '${operation.serverName}' is not healthy ($state)."
                }
                val tool = client.listTools().firstOrNull { it.toolName == operation.toolName }
                    ?: throw IllegalArgumentException(
                        "Stdio MCP server '${operation.serverName}' has no tool '${operation.toolName}'.",
                    )
                // Keep the call suspending: CancelCall cancels this request and the MCP SDK sends
                // notifications/cancelled to the stdio server.
                EnvironmentOperationResult.McpCallToolOutput(tool.call(operation.arguments))
            }
        }
        is EnvironmentOperation.McpReconnect -> {
            checkNotNull(mcpHost) { "Stdio MCP requires an active control session." }
            mcpHost.withClient(operation.serverName) { it.reconnect() }
            EnvironmentOperationResult.McpReconnectOutput
        }
    }

    public actual override suspend fun cancelCall(callId: ExecutionCallId) {
        val process = processMutex.withLock { inFlightCallProcesses.remove(callId) } ?: return
        terminateAndAwaitProcess(process)
    }

    /**
     * Cancels transient in-flight call processes (hooks, one-shot probes) on WebSocket disconnect
     * while leaving running remote terminals alive so they continue reporting over HTTP.
     */
    internal suspend fun cancelInFlightCalls() {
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
            terminal.stdinQueue.close()
            terminal.readyWatcherJob?.cancel()
            terminal.stdinWriterJob?.cancel()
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
            stdinQueue = Channel(capacity = TerminalStdinQueueCapacity),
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

        managed.stdinWriterJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                readyGate.await()
            } catch (_: Throwable) {
                managed.stdinClosed = true
                managed.stdinQueue.close()
                return@launch
            }
            try {
                for (op in managed.stdinQueue) {
                    if (managed.killed) break
                    if (op.chars.isNotEmpty()) {
                        process.stdin.send(op.chars)
                    }
                    if (op.closeInput) {
                        managed.stdinClosed = true
                        process.stdin.close()
                        break
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (closed: ClosedSendChannelException) {
                managed.stdinClosed = true
            } catch (failure: Exception) {
                managed.stdinClosed = true
                ExecutorLogger.debug {
                    "Stdin writer ended for terminal ${managed.terminalId.value}: ${failure.safeClientAgentCause()}"
                }
            } finally {
                managed.stdinClosed = true
                managed.stdinQueue.close()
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
                    managed.stdinQueue.close()
                    managed.stdinWriterJob?.cancel()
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
        if (managed.killed || managed.stdinClosed || managed.process.exitCode.isCompleted) {
            throw ClientAgentToolException(
                code = "SHELL_STDIN_CLOSED",
                message = "Terminal ${operation.terminalId.value} standard input is closed",
            )
        }
        val enqueue = managed.stdinQueue.trySend(StdinOp(operation.chars, operation.closeInput))
        if (enqueue.isClosed) {
            throw ClientAgentToolException(
                code = "SHELL_STDIN_CLOSED",
                message = "Terminal ${operation.terminalId.value} standard input is closed",
            )
        }
        if (enqueue.isFailure) {
            throw ClientAgentToolException(
                code = "STDIN_QUEUE_FULL",
                message = "Terminal ${operation.terminalId.value} stdin queue is full ($TerminalStdinQueueCapacity pending writes)",
            )
        }
        if (operation.closeInput) {
            managed.stdinClosed = true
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
            managed.stdinQueue.close()
            managed.readyWatcherJob?.cancel()
            managed.stdinWriterJob?.cancel()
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
            runCatching { process.stdin.close() }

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

    private suspend fun executeReadMedia(
        operation: EnvironmentOperation.ReadMedia,
    ): EnvironmentOperationResult.MediaRead {
        require(operation.path.isNotBlank()) { "ReadMedia.path must not be blank" }
        require(operation.maxBytes > 0L) { "ReadMedia.maxBytes must be positive: ${operation.maxBytes}" }
        val maxEncodedPayloadBytes = 10 * 1024 * 1024
        val maxRawBytesForBudget = (maxEncodedPayloadBytes.toLong() / 4L) * 3L
        val effectiveMaxBytes = minOf(operation.maxBytes, maxRawBytesForBudget)

        val resolved = pathResolver.resolveFile(operation.workingDirectory, operation.path)
        val metadata = fileSystem.metadataOrNull(resolved.physical)
            ?: throw IllegalArgumentException("Media file does not exist: ${operation.path}")
        require(metadata.isRegularFile) {
            "Media path is not a regular file: ${operation.path}"
        }
        require(metadata.size <= effectiveMaxBytes) {
            "Media file size (${metadata.size} bytes) exceeds maxBytes limit ($effectiveMaxBytes bytes; 10 MiB encoded budget)"
        }

        val bytes = fileSystem.readBytes(resolved.physical, maxByteCount = effectiveMaxBytes + 1L)
        require(bytes.size.toLong() <= effectiveMaxBytes) {
            "Media file size (${bytes.size} bytes) exceeds maxBytes limit ($effectiveMaxBytes bytes; 10 MiB encoded budget)"
        }

        val mimeType = detectMediaMimeType(bytes, resolved.physical.name)
        val encoded = Base64.encode(bytes)
        require(encoded.length <= maxEncodedPayloadBytes) {
            "Encoded media payload (${encoded.length} bytes) exceeds 10 MiB budget"
        }
        return EnvironmentOperationResult.MediaRead(
            mimeType = mimeType,
            dataBase64 = encoded,
            byteSize = bytes.size.toLong(),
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
                started.stdin.send(operation.payloadJson)
                started.stdin.close()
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
    virtualRootDirectory: Path?,
): DefaultClientAgentExecutor = DefaultClientAgentExecutor(
    parentScope = this,
    osPlatform = osPlatform,
    userContextRoots = userContextRoots,
    userHomeOverride = userHomeOverride,
    defaultWorkingDirectory = defaultWorkingDirectory,
    virtualRootDirectory = virtualRootDirectory,
)

private data class StdinOp(
    val chars: String,
    val closeInput: Boolean,
)

private class ManagedTerminal(
    val terminalId: EnvironmentTerminalRef,
    val process: ProcessSession,
    val readyGate: CompletableDeferred<Unit>,
    val stdinQueue: Channel<StdinOp>,
) {
    @Volatile
    var killed: Boolean = false

    @Volatile
    var stdinClosed: Boolean = false

    @Volatile
    var startupFailure: String? = null

    var readyWatcherJob: Job? = null
    var stdinWriterJob: Job? = null
    var reporterJob: Job? = null
}

internal fun detectMediaMimeType(bytes: ByteArray, fileName: String): String {
    bytes.detectRawMediaMimeType()?.let { return it }
    return when (fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        "txt" -> "text/plain"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }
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

private const val TerminalStdinQueueCapacity: Int = 64
