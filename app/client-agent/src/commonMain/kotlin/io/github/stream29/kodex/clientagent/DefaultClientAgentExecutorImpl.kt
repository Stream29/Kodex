@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ChunkStream
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.tool.applypatch.ApplyPatchToolClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecCompletedSessionRetentionMillis
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumOutputByteCount
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumYieldTimeMillis
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    osPlatform: OsPlatform,
    localMcpServers: Map<String, McpServerConfiguration>,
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
    private val localMcpHost: ClientAgentLocalMcpHost = ClientAgentLocalMcpHost(
        parentScope = ownerScope,
        initialServers = localMcpServers,
    )

    private val processMutex: Mutex = Mutex()
    private val inFlightCallProcesses: MutableMap<ExecutionCallId, ProcessSession> = linkedMapOf()
    private val activeShellSessions: MutableMap<Int, TrackedShellSession> = linkedMapOf()
    private var nextSessionId: Int = 1

    private val mutableTerminalExitPushes: MutableSharedFlow<EnvironmentControlFrame.TerminalExitedPush> =
        MutableSharedFlow(extraBufferCapacity = 64)

    public actual override val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush> =
        mutableTerminalExitPushes.asSharedFlow()

    public actual override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
    ): EnvironmentOperationResult = when (operation) {
        is EnvironmentOperation.ExecCommand -> executeShellCommand(callId, agentId, operation, injectedEnv, onChunk)
        is EnvironmentOperation.WriteStdin -> executeWriteStdin(operation)
        is EnvironmentOperation.ReadShellOutput -> executeReadShellOutput(operation)
        is EnvironmentOperation.CloseShellSession -> executeCloseShellSession(operation)
        is EnvironmentOperation.ApplyPatch -> executeApplyPatch(operation)
        is EnvironmentOperation.ReadMedia -> executeReadMedia(operation, onChunk)
        is EnvironmentOperation.ValidateDirectory -> pathResolver.validateDirectory(operation.path)
        is EnvironmentOperation.ListDirectories -> pathResolver.listDirectories(operation.path)
        is EnvironmentOperation.EvaluateContextPaths -> contextScanner.evaluateContextPaths(operation.workingDirectory)
        is EnvironmentOperation.ScanEnvironmentContext -> contextScanner.scanEnvironmentContext(
            workingDirectory = operation.workingDirectory,
            knownFingerprints = operation.knownFingerprints,
        )
        EnvironmentOperation.ListLocalMcpServers -> localMcpHost.listServers()
        is EnvironmentOperation.ListLocalMcpTools -> localMcpHost.listTools(operation.serverName)
        is EnvironmentOperation.CallLocalMcpTool -> localMcpHost.callTool(
            serverName = operation.serverName,
            toolName = operation.toolName,
            argumentsJson = operation.argumentsJson,
        )
        is EnvironmentOperation.ReconnectLocalMcpServer -> localMcpHost.reconnectServer(operation.serverName)
        is EnvironmentOperation.InvokeEnvironmentHook -> executeEnvironmentHook(callId, operation, injectedEnv)
    }

    public actual override suspend fun cancelCall(callId: ExecutionCallId) {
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
        }
        for (session in sessionsToCleanup) {
            session.disconnected = true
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
        runCatching { localMcpHost.close() }
        runCatching { shellClient.close() }
        ownerScope.cancel()
    }

    private suspend fun executeShellCommand(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation.ExecCommand,
        injectedEnv: Map<String, String>,
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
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
        processMutex.withLock {
            inFlightCallProcesses[callId] = process
        }

        var promotedToBackground = false
        return try {
            val yieldMillis = operation.yieldTimeMillis.coerceIn(0L, UnifiedExecMaximumYieldTimeMillis)
            val completedExitCode = if (yieldMillis == 0L) {
                if (process.exitCode.isCompleted) process.exitCode.await() else null
            } else {
                withTimeoutOrNull(yieldMillis.milliseconds) {
                    process.exitCode.await()
                }
            }

            val slice = process.stdout.read(offset = 0uL, limit = UInt.MAX_VALUE)
            val rawBytes = slice.renderedBytes()
            if (rawBytes.isNotEmpty()) {
                emitChunked(ChunkStream.Stdout, rawBytes, onChunk)
            }
            val tokenBudget = operation.maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens
            val outputText = rawBytes.decodeToString().truncateToTokenBudget(tokenBudget)

            if (completedExitCode != null) {
                terminateAndAwaitProcess(process)
                EnvironmentOperationResult.ShellOutput(
                    sessionId = null,
                    registrationNonce = null,
                    output = outputText,
                    exitCode = completedExitCode,
                    running = false,
                    totalBytes = slice.totalByteCount,
                )
            } else {
                val tracked = registerBackgroundSession(
                    process = process,
                    agentId = agentId,
                    commandName = deriveCommandName(operation.command),
                    initialOffset = slice.nextOffset,
                )
                promotedToBackground = true
                EnvironmentOperationResult.ShellOutput(
                    sessionId = tracked.sessionId,
                    registrationNonce = tracked.registrationNonce,
                    output = outputText,
                    exitCode = null,
                    running = true,
                    totalBytes = slice.totalByteCount,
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
                processMutex.withLock {
                    if (inFlightCallProcesses[callId] === process) {
                        inFlightCallProcesses.remove(callId)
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

        val readOffset = session.lastReadOffset
        if (operation.chars.isNotEmpty()) {
            session.process.stdin.send(operation.chars)
        }
        if (operation.closeInput) {
            session.process.stdin.close()
        }
        val yieldMillis = operation.yieldTimeMillis.coerceIn(0L, UnifiedExecMaximumYieldTimeMillis)
        val completedExitCode = session.exitCode ?: if (yieldMillis == 0L) {
            if (session.process.exitCode.isCompleted) session.process.exitCode.await() else null
        } else {
            withTimeoutOrNull(yieldMillis.milliseconds) {
                session.process.exitCode.await()
            }
        }
        if (completedExitCode != null) {
            session.exitCode = completedExitCode
        }
        val slice = session.process.stdout.read(offset = readOffset, limit = UInt.MAX_VALUE)
        session.lastReadOffset = slice.nextOffset
        val tokenBudget = operation.maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens
        val outputText = slice.renderedBytes().decodeToString().truncateToTokenBudget(tokenBudget)
        return EnvironmentOperationResult.ShellOutput(
            sessionId = session.sessionId,
            registrationNonce = session.registrationNonce,
            output = outputText,
            exitCode = completedExitCode,
            running = completedExitCode == null,
            totalBytes = slice.totalByteCount,
        )
    }

    private suspend fun executeReadShellOutput(
        operation: EnvironmentOperation.ReadShellOutput,
    ): EnvironmentOperationResult.ShellOutput {
        val session = processMutex.withLock { activeShellSessions[operation.sessionId] }
            ?: throw IllegalArgumentException("Shell session ${operation.sessionId} does not exist or has expired")
        require(session.registrationNonce == operation.registrationNonce) {
            "Shell session ${operation.sessionId} registrationNonce mismatch"
        }
        val slice = session.process.stdout.read(offset = operation.offset, limit = operation.limit)
        val exitCode = session.exitCode ?: if (session.process.exitCode.isCompleted) {
            runCatching { session.process.exitCode.await() }.getOrNull()?.also { session.exitCode = it }
        } else {
            null
        }
        return EnvironmentOperationResult.ShellOutput(
            sessionId = session.sessionId,
            registrationNonce = session.registrationNonce,
            output = slice.renderedBytes().decodeToString(),
            exitCode = exitCode,
            running = exitCode == null,
            totalBytes = slice.totalByteCount,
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
            activeShellSessions.remove(operation.sessionId)
            found
        }
        session.closedByClient = true
        session.exitWatcherJob?.cancel()
        val exitCode = terminateAndAwaitProcess(session.process) ?: session.exitCode
        val slice = runCatching { session.process.stdout.read(offset = session.lastReadOffset, limit = UInt.MAX_VALUE) }
            .getOrNull()
        return EnvironmentOperationResult.ShellOutput(
            sessionId = session.sessionId,
            registrationNonce = session.registrationNonce,
            output = slice?.renderedBytes()?.decodeToString().orEmpty(),
            exitCode = exitCode,
            running = false,
            totalBytes = slice?.totalByteCount ?: 0uL,
        )
    }

    private suspend fun registerBackgroundSession(
        process: ProcessSession,
        agentId: AgentId?,
        commandName: String,
        initialOffset: ULong,
    ): TrackedShellSession {
        val tracked = processMutex.withLock {
            val allocatedId = allocateSessionIdLocked()
            val nonce = randomHexNonce()
            TrackedShellSession(
                sessionId = allocatedId,
                registrationNonce = nonce,
                agentId = agentId,
                commandName = commandName,
                process = process,
                lastReadOffset = initialOffset,
            ).also { created ->
                activeShellSessions[allocatedId] = created
            }
        }
        tracked.exitWatcherJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val exitCode = try {
                process.exitCode.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                evictSessionIfSame(tracked)
                return@launch
            }
            tracked.exitCode = exitCode
            if (!tracked.closedByClient && !tracked.disconnected && tracked.agentId != null) {
                val tailOutput = readTailOutput(process)
                mutableTerminalExitPushes.tryEmit(
                    EnvironmentControlFrame.TerminalExitedPush(
                        generation = ConnectionGeneration(1L),
                        agentId = tracked.agentId,
                        sessionId = tracked.sessionId,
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
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
    ): EnvironmentOperationResult.MediaRead {
        require(operation.path.isNotBlank()) { "ReadMedia.path must not be blank" }
        require(operation.maxBytes > 0L) { "ReadMedia.maxBytes must be positive: ${operation.maxBytes}" }

        val resolved = pathResolver.resolveFile(operation.workingDirectory, operation.path)
        val metadata = fileSystem.metadataOrNull(resolved.physical)
            ?: throw IllegalArgumentException("Media file does not exist: ${operation.path}")
        require(metadata.isRegularFile) {
            "Media path is not a regular file: ${operation.path}"
        }
        require(metadata.size <= operation.maxBytes) {
            "Media file size (${metadata.size} bytes) exceeds maxBytes limit (${operation.maxBytes} bytes)"
        }

        val bytes = fileSystem.readBytes(resolved.physical, maxByteCount = operation.maxBytes + 1L)
        require(bytes.size.toLong() <= operation.maxBytes) {
            "Media file size (${bytes.size} bytes) exceeds maxBytes limit (${operation.maxBytes} bytes)"
        }

        val mimeType = detectMediaMimeType(bytes, resolved.physical.name)
        if (bytes.isNotEmpty()) {
            emitChunked(ChunkStream.MediaBytes, bytes, onChunk)
        }
        return EnvironmentOperationResult.MediaRead(
            mimeType = mimeType,
            dataBase64 = Base64.encode(bytes),
            byteSize = bytes.size.toLong(),
        )
    }

    private suspend fun executeEnvironmentHook(
        callId: ExecutionCallId,
        operation: EnvironmentOperation.InvokeEnvironmentHook,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult.HookInvoked {
        require(operation.command.isNotBlank()) { "InvokeEnvironmentHook.command must not be blank" }
        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        var process: ProcessSession? = null
        return try {
            val exitCode = withTimeout(EnvironmentHookTimeout) {
                val started = shellClient.start(
                    ShellProcessCommand(
                        command = operation.command,
                        workingDirectory = resolvedWorkdir.physical,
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

    private suspend fun terminateAndAwaitProcess(process: ProcessSession): Int? {
        runCatching { process.close() }
        return runCatching {
            withTimeoutOrNull(ProcessShutdownWaitMillis) {
                process.exitCode.await()
            }
        }.getOrNull()
    }

    private suspend fun readTailOutput(process: ProcessSession): String {
        val probe = runCatching { process.stdout.read(offset = 0uL, limit = 0u) }.getOrNull() ?: return ""
        val total = probe.totalByteCount
        if (total == 0uL) return ""
        val tailStart = if (total > TerminalExitTailMaxBytes) total - TerminalExitTailMaxBytes else 0uL
        val slice = runCatching {
            process.stdout.read(offset = tailStart, limit = TerminalExitTailMaxBytes.toUInt())
        }.getOrNull() ?: return ""
        return slice.renderedBytes().decodeToString()
    }

    private fun resolveShell(requestedShell: String?): Shell {
        if (requestedShell.isNullOrBlank()) return Shell.default
        val shellType = requestedShell.shellTypeOrNull()
            ?: throw IllegalArgumentException("Unsupported shell: '$requestedShell'")
        return Shell(type = shellType, path = Path(requestedShell))
    }

    private suspend fun emitChunked(
        stream: ChunkStream,
        bytes: ByteArray,
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
    ) {
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + StreamChunkSizeBytes, bytes.size)
            val slice = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
            onChunk(stream, slice)
            offset = end
        }
    }
}

public actual fun CoroutineScope.DefaultClientAgentExecutor(
    osPlatform: OsPlatform,
    localMcpServers: Map<String, McpServerConfiguration>,
    userContextRoots: List<Path>?,
    userHomeOverride: Path?,
    defaultWorkingDirectory: Path?,
    virtualRootDirectory: Path?,
): DefaultClientAgentExecutor = DefaultClientAgentExecutor(
    parentScope = this,
    osPlatform = osPlatform,
    localMcpServers = localMcpServers,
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
) {
    var exitCode: Int? = null
    var closedByClient: Boolean = false
    var disconnected: Boolean = false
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

private fun String.truncateToTokenBudget(maxOutputTokens: Long): String {
    val bytes = encodeToByteArray()
    val byteBudget = minOf(
        maxOutputTokens.coerceAtMost(UnifiedExecMaximumOutputByteCount.toLong() / 4L) * 4L,
        UnifiedExecMaximumOutputByteCount.toLong(),
    ).toInt()
    if (bytes.size <= byteBudget) return this
    if (byteBudget <= 0) {
        val originalTokens = (bytes.size.toLong() + 3L) / 4L
        return "...$originalTokens tokens truncated..."
    }
    val headBudget = byteBudget / 2
    val tailBudget = byteBudget - headBudget
    var headEnd = minOf(bytes.size, headBudget)
    while (headEnd in 1 until bytes.size && (bytes[headEnd].toInt() and 0b1100_0000) == 0b1000_0000) {
        headEnd -= 1
    }
    var tailStart = (bytes.size - tailBudget).coerceAtLeast(0)
    while (tailStart < bytes.size && (bytes[tailStart].toInt() and 0b1100_0000) == 0b1000_0000) {
        tailStart += 1
    }
    val omittedTokens = ((bytes.size - byteBudget).toLong() + 3L) / 4L
    val prefix = bytes.decodeToString(endIndex = headEnd)
    val suffix = bytes.decodeToString(startIndex = tailStart)
    return "$prefix...$omittedTokens tokens truncated...$suffix"
}

internal fun detectMediaMimeType(bytes: ByteArray, fileName: String): String {
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte()
    ) {
        return "image/png"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    if (bytes.size >= 6) {
        val header = bytes.decodeToString(startIndex = 0, endIndex = 6)
        if (header == "GIF87a" || header == "GIF89a") return "image/gif"
    }
    if (bytes.size >= 12) {
        val riff = bytes.decodeToString(startIndex = 0, endIndex = 4)
        val webp = bytes.decodeToString(startIndex = 8, endIndex = 12)
        if (riff == "RIFF" && webp == "WEBP") return "image/webp"
    }
    if (bytes.size >= 5 && bytes.decodeToString(startIndex = 0, endIndex = 5) == "%PDF-") {
        return "application/pdf"
    }
    if (bytes.size >= 2 && bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()) {
        return "image/bmp"
    }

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
private const val ProcessShutdownWaitMillis: Long = 3_000L
private const val StreamChunkSizeBytes: Int = 64 * 1024
private const val TerminalExitTailMaxBytes: ULong = 4096uL
