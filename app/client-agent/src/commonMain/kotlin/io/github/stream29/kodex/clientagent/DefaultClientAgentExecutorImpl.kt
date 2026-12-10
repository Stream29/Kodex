@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.tool.applypatch.ApplyPatchToolClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecCompletedSessionRetentionMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumYieldTimeMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMinimumYieldTimeMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecWindowsMinimumYieldTimeMillis
import io.github.stream29.kodex.tool.unifiedexec.truncateUnifiedExecOutputToTokenBudget
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.images.detectRawMediaMimeType
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import io.github.stream29.kodex.utils.shellclient.default
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import io.github.stream29.kodex.utils.shellclient.shellTypeOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public actual class DefaultClientAgentExecutor internal constructor(
    parentScope: CoroutineScope,
    private val osPlatform: OsPlatform,
    userContextRoots: List<Path>?,
    userHomeOverride: Path?,
    defaultWorkingDirectory: Path?,
    virtualRootDirectory: Path?,
    private val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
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

    private val processMutex: Mutex = Mutex()
    private val inFlightCallProcesses: MutableMap<ExecutionCallId, ProcessSession> = linkedMapOf()
    private val activeShellSessions: MutableMap<Int, TrackedShellSession> = linkedMapOf()
    private val pendingResultSentGates: MutableMap<ExecutionCallId, CompletableDeferred<Unit>> = linkedMapOf()
    private var nextSessionId: Int = 1

    private val mutableTerminalOutputPushes: MutableSharedFlow<EnvironmentControlFrame.TerminalOutputPush> =
        MutableSharedFlow(extraBufferCapacity = 256)

    public actual override val terminalOutputPushes: Flow<EnvironmentControlFrame.TerminalOutputPush> =
        mutableTerminalOutputPushes.asSharedFlow()

    private val mutableTerminalExitPushes: MutableSharedFlow<EnvironmentControlFrame.TerminalExitedPush> =
        MutableSharedFlow(extraBufferCapacity = 64)

    public actual override val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush> =
        mutableTerminalExitPushes.asSharedFlow()

    internal fun createStdioMcpHost(
        daemonScope: CoroutineScope,
        environmentId: EnvironmentId,
    ): ClientAgentStdioMcpHost =
        ClientAgentStdioMcpHost(daemonScope, environmentId, pathResolver.effectiveUserHomePhysical())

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
        is EnvironmentOperation.ExecCommand -> executeShellCommand(callId, agentId, operation, injectedEnv)
        is EnvironmentOperation.WriteStdin -> executeWriteStdin(operation)
        is EnvironmentOperation.CloseShellSession -> executeCloseShellSession(operation)
        is EnvironmentOperation.ApplyPatch -> executeApplyPatch(operation)
        is EnvironmentOperation.ReadMedia -> executeReadMedia(operation)
        is EnvironmentOperation.ValidateDirectory -> pathResolver.validateDirectory(operation.path)
        is EnvironmentOperation.ListDirectories -> pathResolver.listDirectories(operation.path)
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

    public actual override fun onCallResultSent(callId: ExecutionCallId) {
        val gate = pendingResultSentGates.remove(callId)
        gate?.complete(Unit)
    }

    public actual override suspend fun cancelCall(callId: ExecutionCallId) {
        pendingResultSentGates.remove(callId)?.complete(Unit)
        val process = processMutex.withLock { inFlightCallProcesses.remove(callId) } ?: return
        terminateAndAwaitProcess(process)
    }

    public actual override suspend fun cleanupDisconnected() {
        val processesToTerminate = mutableListOf<ProcessSession>()
        val sessionsToCleanup = mutableListOf<TrackedShellSession>()
        processMutex.withLock {
            processesToTerminate += inFlightCallProcesses.values
            inFlightCallProcesses.clear()
            sessionsToCleanup += activeShellSessions.values
            activeShellSessions.clear()
            pendingResultSentGates.values.forEach { it.complete(Unit) }
            pendingResultSentGates.clear()
        }
        for (session in sessionsToCleanup) {
            session.disconnected = true
            session.resultSentGate.complete(Unit)
            session.outputStreamerJob?.cancel()
            session.exitWatcherJob?.cancel()
            processesToTerminate += session.process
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

    private suspend fun executeShellCommand(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation.ExecCommand,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult.ShellOutput {
        require(operation.command.isNotBlank()) { "ExecCommand.command must not be blank" }
        require(operation.yieldTimeMillis >= 0L) { "ExecCommand.yieldTimeMillis must not be negative" }
        operation.maxOutputTokens?.let { maxTokens ->
            require(maxTokens >= 0) { "ExecCommand.maxOutputTokens must not be negative" }
        }

        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        val shell = resolveShell(operation.shell)
        val command = ShellProcessCommand(
            command = operation.command,
            workingDirectory = resolvedWorkdir.physical,
            shell = shell,
            login = operation.login,
            tty = operation.tty,
            environment = injectedEnv,
        )

        val process = shellClient.start(command)
        var registeredInFlight = false
        var promotedToBackground = false
        return try {
            processMutex.withLock {
                inFlightCallProcesses[callId] = process
                registeredInFlight = true
            }
            val minYield = if (osPlatform == OsPlatform.Windows) {
                UnifiedExecWindowsMinimumYieldTimeMillis
            } else {
                UnifiedExecMinimumYieldTimeMillis
            }
            val yieldMillis = if (operation.yieldTimeMillis == 0L) {
                0L
            } else {
                operation.yieldTimeMillis.coerceIn(minYield, UnifiedExecMaximumYieldTimeMillis)
            }
            val completedExitCode = if (yieldMillis == 0L) {
                if (process.exitCode.isCompleted) readExitCode(process, "call $callId") else null
            } else {
                withTimeoutOrNull(yieldMillis.milliseconds) {
                    readExitCode(process, "call $callId")
                }
            }

            val slice = process.stdout.read(offset = 0uL, limit = UInt.MAX_VALUE)
            val rawBytes = slice.renderedBytes()
            val tokenBudget = operation.maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens
            val truncated = rawBytes.decodeToString().truncateUnifiedExecOutputToTokenBudget(tokenBudget)

            // Re-check exit completion synchronously before promoting to background so initial ShellOutput
            // is serialized with exit state.
            val finalExitCode = completedExitCode
                ?: if (process.exitCode.isCompleted) readExitCode(process, "call $callId") else null

            if (finalExitCode != null) {
                terminateAndAwaitProcess(process)
                EnvironmentOperationResult.ShellOutput(
                    sessionId = null,
                    registrationNonce = null,
                    output = truncated.text,
                    exitCode = finalExitCode,
                    running = false,
                    totalBytes = slice.totalByteCount,
                    originalTokenCount = truncated.originalTokenCount,
                )
            } else {
                val resultSentGate = CompletableDeferred<Unit>()
                val tracked = registerBackgroundSession(
                    callId = callId,
                    process = process,
                    agentId = agentId,
                    commandName = deriveCommandName(operation.command),
                    initialOffset = slice.nextOffset,
                    resultSentGate = resultSentGate,
                )
                promotedToBackground = true
                EnvironmentOperationResult.ShellOutput(
                    sessionId = tracked.sessionId,
                    registrationNonce = tracked.registrationNonce,
                    output = truncated.text,
                    exitCode = null,
                    running = true,
                    totalBytes = slice.totalByteCount,
                    originalTokenCount = truncated.originalTokenCount,
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (!promotedToBackground) {
                    terminateAndAwaitProcess(process)
                }
            }
            throw cancelled
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                if (!promotedToBackground) {
                    terminateAndAwaitProcess(process)
                }
            }
            throw failure
        } finally {
            withContext(NonCancellable) {
                if (registeredInFlight) {
                    processMutex.withLock {
                        if (inFlightCallProcesses[callId] === process) {
                            inFlightCallProcesses.remove(callId)
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeWriteStdin(
        operation: EnvironmentOperation.WriteStdin,
    ): EnvironmentOperationResult.ShellOutput {
        require(operation.yieldTimeMillis >= 0L) { "WriteStdin.yieldTimeMillis must not be negative" }
        operation.maxOutputTokens?.let { maxTokens ->
            require(maxTokens >= 0) { "WriteStdin.maxOutputTokens must not be negative" }
        }
        val session = processMutex.withLock { activeShellSessions[operation.sessionId] }
            ?: throw IllegalArgumentException("Shell session ${operation.sessionId} does not exist or has expired")
        require(session.registrationNonce == operation.registrationNonce) {
            "Shell session ${operation.sessionId} registrationNonce mismatch"
        }

        val readOffset = session.lastReadOffset
        if (operation.chars.isNotEmpty()) {
            session.process.stdin.send(operation.chars)
        }
        if (operation.closeInput) {
            session.process.stdin.close()
        }
        val yieldMillis = operation.yieldTimeMillis.coerceIn(0L, UnifiedExecMaximumYieldTimeMillis)
        val context = "shell session ${session.sessionId}"
        val completedExitCode = session.exitCode ?: if (yieldMillis == 0L) {
            if (session.process.exitCode.isCompleted) readExitCode(session.process, context) else null
        } else {
            withTimeoutOrNull(yieldMillis.milliseconds) {
                readExitCode(session.process, context)
            }
        }
        if (completedExitCode != null) {
            session.exitCode = completedExitCode
        }
        val slice = session.process.stdout.read(offset = readOffset, limit = UInt.MAX_VALUE)
        session.lastReadOffset = slice.nextOffset
        val tokenBudget = operation.maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens
        val truncated = slice.renderedBytes().decodeToString().truncateUnifiedExecOutputToTokenBudget(tokenBudget)
        return EnvironmentOperationResult.ShellOutput(
            sessionId = session.sessionId,
            registrationNonce = session.registrationNonce,
            output = truncated.text,
            exitCode = completedExitCode,
            running = completedExitCode == null,
            totalBytes = slice.totalByteCount,
            originalTokenCount = truncated.originalTokenCount,
        )
    }

    private suspend fun executeCloseShellSession(
        operation: EnvironmentOperation.CloseShellSession,
    ): EnvironmentOperationResult.ShellOutput {
        val session = processMutex.withLock {
            val found = activeShellSessions[operation.sessionId]
                ?: throw IllegalArgumentException("Shell session ${operation.sessionId} does not exist or has expired")
            require(found.registrationNonce == operation.registrationNonce) {
                "Shell session ${operation.sessionId} registrationNonce mismatch"
            }
            found
        }
        session.closedByClient = true
        session.resultSentGate.complete(Unit)
        session.outputStreamerJob?.cancel()
        val exitCode = terminateAndAwaitProcess(
            session.process, context = "shell session ${session.sessionId}", reportFailureToCaller = true,
        ) ?: session.exitCode
        if (exitCode != null) {
            session.exitCode = exitCode
        }
        if (session.exitWatcherJob == null) {
            session.exitWatcherJob = ownerScope.launch {
                delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
                evictSessionIfSame(session)
            }
        }
        val slice = try {
            session.process.stdout.read(offset = session.lastReadOffset, limit = UInt.MAX_VALUE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException("Could not read output for closed shell session ${session.sessionId}", failure)
        }
        return EnvironmentOperationResult.ShellOutput(
            sessionId = session.sessionId,
            registrationNonce = session.registrationNonce,
            output = slice.renderedBytes().decodeToString(),
            exitCode = exitCode,
            running = false,
            totalBytes = slice.totalByteCount,
        )
    }

    private suspend fun registerBackgroundSession(
        callId: ExecutionCallId,
        process: ProcessSession,
        agentId: AgentId?,
        commandName: String,
        initialOffset: ULong,
        resultSentGate: CompletableDeferred<Unit>,
    ): TrackedShellSession {
        val tracked = processMutex.withLock {
            val allocatedId = allocateSessionIdLocked()
            val nonce = randomHexNonce()
            pendingResultSentGates[callId] = resultSentGate
            TrackedShellSession(
                sessionId = allocatedId,
                registrationNonce = nonce,
                agentId = agentId,
                commandName = commandName,
                process = process,
                lastReadOffset = initialOffset,
                pushedOffset = initialOffset,
                resultSentGate = resultSentGate,
            ).also { created ->
                activeShellSessions[allocatedId] = created
            }
        }
        tracked.outputStreamerJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(ResultSentGateTimeoutMillis) {
                tracked.resultSentGate.await()
            }
            process.stdout.totalByteCount
                .takeWhile { !tracked.closedByClient && !tracked.disconnected }
                .collect { total ->
                    if (total > tracked.pushedOffset) {
                        pushOutputSinceCursor(tracked)
                    }
                }
        }
        tracked.exitWatcherJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val exitCode = try {
                readExitCode(process, "shell session ${tracked.sessionId}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ExecutorLogger.warn { failure.safeClientAgentCause() }
                tracked.outputStreamerJob?.cancelAndJoin()
                terminateAndAwaitProcess(process, context = "shell session ${tracked.sessionId}")
                // Keep the failed deferred accessible to WriteStdin / CloseShellSession
                // during the same retention window as an ordinary exited session.
                delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
                evictSessionIfSame(tracked)
                return@launch
            }
            tracked.exitCode = exitCode
            // Ensure initial CallResult(ShellOutput) has been sent before pushing TerminalOutputPush/TerminalExitedPush.
            withTimeoutOrNull(ResultSentGateTimeoutMillis) {
                tracked.resultSentGate.await()
            }
            tracked.outputStreamerJob?.cancelAndJoin()
            if (!tracked.closedByClient && !tracked.disconnected) {
                pushOutputSinceCursor(tracked)
                val tailOutput = try {
                    readTailOutput(process)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val reason = "Could not read tail output for shell session ${tracked.sessionId}: ${failure.safeClientAgentCause()}"
                    ExecutorLogger.warn { reason }
                    reason
                }
                mutableTerminalExitPushes.emit(
                    EnvironmentControlFrame.TerminalExitedPush(
                        generation = ConnectionGeneration(1L),
                        agentId = tracked.agentId,
                        sessionId = tracked.sessionId,
                        registrationNonce = tracked.registrationNonce,
                        commandName = tracked.commandName,
                        tailOutput = tailOutput,
                        exitCode = exitCode,
                    ),
                )
            }
            delay(UnifiedExecCompletedSessionRetentionMillis.milliseconds)
            evictSessionIfSame(tracked)
        }
        return tracked
    }

    private suspend fun pushOutputSinceCursor(tracked: TrackedShellSession) {
        tracked.streamMutex.withLock {
            while (!tracked.closedByClient && !tracked.disconnected) {
                val slice = try {
                    tracked.process.stdout.read(
                        offset = tracked.pushedOffset,
                        limit = TerminalOutputPushChunkBytes,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ExecutorLogger.warn {
                        "Could not read output at offset ${tracked.pushedOffset} for shell session " +
                            "${tracked.sessionId}: ${failure.safeClientAgentCause()}"
                    }
                    return
                }
                if (slice.nextOffset <= tracked.pushedOffset) return
                val bytes = if (slice.omittedByteCount > 0uL) slice.renderedBytes() else slice.head
                if (bytes.isNotEmpty()) {
                    mutableTerminalOutputPushes.emit(
                        EnvironmentControlFrame.TerminalOutputPush(
                            generation = ConnectionGeneration(1L),
                            sessionId = tracked.sessionId,
                            registrationNonce = tracked.registrationNonce,
                            offset = slice.offset,
                            dataBase64 = Base64.encode(bytes),
                            omittedByteCount = slice.omittedByteCount,
                        ),
                    )
                }
                tracked.pushedOffset = slice.nextOffset
                if (slice.nextOffset >= slice.totalByteCount) return
            }
        }
    }

    private fun allocateSessionIdLocked(): Int {
        var candidate = nextSessionId
        while (candidate in activeShellSessions) {
            candidate = if (candidate == Int.MAX_VALUE) 1 else candidate + 1
        }
        nextSessionId = if (candidate == Int.MAX_VALUE) 1 else candidate + 1
        return candidate
    }

    private suspend fun evictSessionIfSame(tracked: TrackedShellSession) {
        processMutex.withLock {
            if (activeShellSessions[tracked.sessionId] === tracked) {
                activeShellSessions.remove(tracked.sessionId)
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

    private suspend fun readTailOutput(process: ProcessSession): String {
        val probe = process.stdout.read(offset = 0uL, limit = 0u)
        val total = probe.totalByteCount
        if (total == 0uL) return ""
        val tailStart = if (total > TerminalExitTailMaxBytes) total - TerminalExitTailMaxBytes else 0uL
        val slice = process.stdout.read(offset = tailStart, limit = TerminalExitTailMaxBytes.toUInt())
        return slice.renderedBytes().decodeToString()
    }

    private fun resolveShell(requestedShell: String?): Shell {
        if (requestedShell.isNullOrBlank()) return Shell.default
        val shellType = requestedShell.shellTypeOrNull()
            ?: throw IllegalArgumentException("Unsupported shell: '$requestedShell'")
        return Shell(type = shellType, path = Path(requestedShell))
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

private class TrackedShellSession(
    val sessionId: Int,
    val registrationNonce: String,
    val agentId: AgentId?,
    val commandName: String,
    val process: ProcessSession,
    var lastReadOffset: ULong,
    var pushedOffset: ULong,
    val resultSentGate: CompletableDeferred<Unit>,
) {
    val streamMutex: Mutex = Mutex()
    var exitCode: Int? = null
    var closedByClient: Boolean = false
    var disconnected: Boolean = false
    var outputStreamerJob: Job? = null
    var exitWatcherJob: Job? = null
}

private fun deriveCommandName(command: String): String =
    command.trim().lineSequence().firstOrNull()?.take(80)?.ifBlank { "shell" } ?: "shell"

private fun randomHexNonce(): String {
    val bytes = Random.nextBytes(16)
    val hex = "0123456789abcdef"
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val value = bytes[i].toInt() and 0xFF
        chars[i * 2] = hex[value ushr 4]
        chars[i * 2 + 1] = hex[value and 0x0F]
    }
    return chars.concatToString()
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
private const val ResultSentGateTimeoutMillis: Long = 2_000L
private const val TerminalExitTailMaxBytes: ULong = 4096uL
private const val TerminalOutputPushChunkBytes: UInt = 65_536u
