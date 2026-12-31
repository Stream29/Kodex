@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
@file:OptIn(io.github.stream29.kodex.utils.shellclient.ManagedShellSessionApi::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TerminalOutputFollowChunkBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputPullError
import io.github.stream29.kodex.env.protocol.TerminalOutputPullStatus
import io.github.stream29.kodex.env.protocol.encodeTerminalOutputChunk
import io.github.stream29.kodex.tool.applypatch.applyWith
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import io.github.stream29.kodex.utils.applypatch.parsePatch
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.shellclient.InteractiveStdout
import io.github.stream29.kodex.utils.shellclient.ManagedShellSession
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.ProcessStdinClosedException
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.resolveDefaultHostCommandShell
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds

internal class ClientAgentToolException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

public actual class DefaultClientAgentExecutor internal constructor(
    parentScope: CoroutineScope,
    private val osPlatform: OsPlatform,
    userContextRoots: List<Path>? = null,
    userHomeOverride: Path? = null,
    defaultWorkingDirectory: Path? = null,
    private val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    openFile: suspend (Path) -> EnvironmentOperationResult.LocalFileOpened = { openFileOnHost(osPlatform, it) },
    private val terminalReportHeartbeatMillis: Long = io.github.stream29.kodex.env.protocol.DefaultTerminalReportHeartbeatMillis,
    private val oneShotWarning: ((String) -> Unit)? = null,
) : ClientAgentExecutor {
    private val ownerScope: CoroutineScope = parentScope.supervisorChildScope()
    private val shellClient: ShellClient = ownerScope.ShellClient()
    private val processClient = ownerScope.ProcessClient()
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
    private val transientCalls = linkedMapOf<ExecutionCallId, Job>()
    private val activeTerminals: MutableMap<ScriptRunRef, ManagedTerminal> = linkedMapOf()
    internal val terminalOutputs = TerminalOutputRegistry(ownerScope)

    @Volatile
    private var terminalReporting: TerminalMetadataBinding? = null

    internal fun bindTerminalMetadataTransport(environmentId: EnvironmentId, transport: TerminalMetadataTransport?) {
        terminalReporting = transport?.let { TerminalMetadataBinding(environmentId, it) }
    }

    public actual override fun attachTerminalReportHttpClient(
        environmentId: EnvironmentId,
        httpClient: HttpClient,
        backendHttpBaseUrl: String,
        token: String,
    ) {
        fileTransferClient = ClientAgentFileTransferClient(httpClient, backendHttpBaseUrl, token)
        bindTerminalMetadataTransport(
            environmentId,
            HttpTerminalMetadataTransport(
                httpClient = httpClient,
                httpBaseUrl = backendHttpBaseUrl,
                token = token,
            ),
        )
    }

    public actual override val supportsHostBridges: Boolean get() = true

    public actual override fun hostUserHomeDirectory(): Path? = pathResolver.effectiveUserHomePhysical()

    internal suspend fun activeTerminalCount(): Int = processMutex.withLock {
        activeTerminals.values.count { it.handoff.isCompleted }
    }

    public actual override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult = when (operation) {
        is EnvironmentOperation.SpawnTerminal -> executeSpawnTerminal(operation, injectedEnv)
        is EnvironmentOperation.WriteTerminal -> executeWriteTerminal(operation)
        is EnvironmentOperation.KillTerminal -> executeKillTerminal(operation)
        is EnvironmentOperation.ReadTerminalOutput -> executeReadTerminalOutput(operation)
        is EnvironmentOperation.RunOneShotCommand -> withTransientCall(callId) { executeRunOneShotCommand(operation) }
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
        is EnvironmentOperation.InvokeEnvironmentHook -> withTransientCall(callId) {
            executeEnvironmentHook(operation, injectedEnv)
        }
        is EnvironmentOperation.McpCallTool,
        is EnvironmentOperation.McpReconnect,
        -> error("Stdio MCP requires an active control session.")
    }

    private suspend fun <T> withTransientCall(callId: ExecutionCallId, block: suspend () -> T): T = coroutineScope {
        val operation = coroutineContext.job
        processMutex.withLock {
            ownerScope.ensureActive()
            operation.ensureActive()
            check(callId !in transientCalls) { "Transient call is already active" }
            transientCalls[callId] = operation
        }
        try {
            block()
        } finally {
            withContext(NonCancellable) {
                processMutex.withLock {
                    if (transientCalls[callId] === operation) transientCalls.remove(callId)
                }
            }
        }
    }

    public actual override suspend fun cancelCall(callId: ExecutionCallId) {
        processMutex.withLock { transientCalls[callId] }?.cancel()
    }

    /**
     * Cancels transient in-flight call processes (hooks, one-shot probes) on WebSocket disconnect
     * while leaving running remote terminals alive so they continue reporting over HTTP.
     */
    public actual override suspend fun cancelInFlightCalls() {
        val caller = currentCoroutineContext().job
        val calls = processMutex.withLock { transientCalls.values.toList() }
        calls.forEach { it.cancel() }
        withContext(NonCancellable) {
            for (call in calls) if (call !== caller) call.join()
        }
    }

    public actual override suspend fun cleanupDisconnected() {
        val failure = cleanupDisconnectedCollectingFailures()
        if (failure != null) {
            if (failure is Error) throw failure
            failure.suppressedExceptions.firstOrNull { it is Error }?.let { throw it }
            ExecutorLogger.warn {
                "Errors during disconnect cleanup: ${failure.safeClientAgentCause()}"
            }
        }
    }

    internal suspend fun cleanupDisconnectedCollectingFailures(): Throwable? {
        var failure: Throwable? = null
        try {
            cancelInFlightCalls()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        val terminalsToCleanup = processMutex.withLock { activeTerminals.values.toList() }
        for (terminal in terminalsToCleanup) {
            try {
                when (val outcome = terminateManagedTerminal(terminal, fromReporter = false)) {
                    TerminationOutcome.Confirmed -> Unit
                    is TerminationOutcome.Unconfirmed -> {
                        val unconfirmed = IllegalStateException(
                            "Terminal ${terminal.terminalId.value} termination during disconnect cleanup was not confirmed; " +
                                "retaining registration: ${outcome.message}",
                            outcome.cause,
                        )
                        ExecutorLogger.warn { unconfirmed.message.orEmpty() }
                        failure = mergeCleanupFailure(failure, unconfirmed)
                    }
                }
            } catch (cause: Throwable) {
                if (cause !is Error) {
                    ExecutorLogger.warn {
                        "Failed to terminate terminal ${terminal.terminalId.value} during disconnect cleanup: " +
                            cause.safeClientAgentCause()
                    }
                }
                failure = mergeCleanupFailure(failure, cause)
            }
        }
        val remaining = processMutex.withLock { activeTerminals.size }
        if (remaining > 0) {
            failure = mergeCleanupFailure(
                failure,
                IllegalStateException("$remaining terminal(s) remained registered after shutdown cleanup"),
            )
        }
        return failure
    }

    internal suspend fun closeAndJoin(): Throwable? = withContext(NonCancellable) {
        var failure: Throwable? = null
        try {
            terminalOutputs.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            processClient.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            shellClient.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            ownerScope.cancel()
            ownerScope.coroutineContext[Job]?.join()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        failure
    }

    public actual override fun close() {
        var failure: Throwable? = null
        try {
            terminalOutputs.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            processClient.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            shellClient.close()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        try {
            ownerScope.cancel()
        } catch (cause: Throwable) {
            failure = mergeCleanupFailure(failure, cause)
        }
        if (failure != null) throw failure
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

        val mergedEnv = if (osPlatform == OsPlatform.Windows) {
            // Windows treats case variants as the same variable, unlike Kotlin maps.
            operation.env.filterKeys { key -> injectedEnv.keys.none { it.equals(key, ignoreCase = true) } } + injectedEnv
        } else {
            operation.env + injectedEnv
        }
        // Pin the authenticated binding and the original ticket together across launch and retries.
        val reporting = terminalReporting
        val dispatch = reporting?.let { TerminalDispatch(it.environmentId, operation.dispatchTicket) }
        val process = shellClient.launchShellCommand(
            shell = operation.shellSpec,
            command = operation.command,
            workingDirectory = resolvedWorkdir.physical,
            environment = mergedEnv,
            tty = operation.tty,
            login = operation.login,
            requireOutputAck = false,
            interactiveOutput = reporting != null,
        )

        handOffTerminal(
            terminalId = operation.terminalId,
            process = process,
            dispatch = dispatch,
            metadataTransport = reporting?.transport,
        )
        return EnvironmentOperationResult.SpawnTerminalStarted
    }

    private suspend fun handOffTerminal(
        terminalId: ScriptRunRef,
        process: ProcessSession,
        dispatch: TerminalDispatch?,
        metadataTransport: TerminalMetadataTransport?,
    ) {
        val managed = ManagedTerminal(terminalId, process, dispatch)
        try {
            val output = process.stdout
            // Identity is not a mode switch. Interactive terminals report metadata only.
            if (output is InteractiveStdout) {
                check(dispatch != null && metadataTransport != null)
            } else {
                check(metadataTransport == null)
            }
            // Reserve the ref before touching the registry. A short process may notify onSeal
            // inline; writes and termination wait outside the mutex for this exact handoff.
            processMutex.withLock {
                ownerScope.ensureActive()
                if (terminalId in activeTerminals) {
                    throw ClientAgentToolException(
                        code = "DUPLICATE_TERMINAL",
                        message = "Terminal ${terminalId.value} is already running on this environment",
                    )
                }
                activeTerminals[terminalId] = managed
            }
            val lifecycle = ownerScope.async(start = CoroutineStart.LAZY) { watchManagedTerminal(managed) }
            managed.lifecycleJob = lifecycle
            managed.reporterJob = if (output is InteractiveStdout) {
                val reporter = TerminalMetadataReporter(
                    managed.terminalId,
                    checkNotNull(managed.dispatch),
                    checkNotNull(metadataTransport),
                    terminalReportHeartbeatMillis,
                    output.totalByteCount,
                    output.seal,
                    managed.process.exitCode,
                    isKilled = { managed.killed },
                    onGone = { handleReporterGone(managed) },
                )
                ownerScope.launch(start = CoroutineStart.LAZY) { reporter.run() }
            } else {
                null
            }
            ownerScope.ensureActive()
            if (output is InteractiveStdout) {
                val identity = checkNotNull(managed.dispatch)
                terminalOutputs.register(identity.environmentId, terminalId, identity.dispatchTicket, output)
            }
            managed.handoff.complete(true)
            lifecycle.start()
            managed.reporterJob?.start()
        } catch (failure: Throwable) {
            if (!managed.handoff.isCompleted) {
                withContext(NonCancellable) {
                    managed.lifecycleJob?.cancel()
                    managed.reporterJob?.cancel()
                    evictTerminalIfSame(managed)
                    managed.handoff.complete(false)
                    terminateAndAwaitProcess(process, context = "unhanded terminal ${terminalId.value}")
                }
            }
            throw failure
        }
    }

    // The single release observer belongs to the executor, not to the reporter or a kill caller.
    private suspend fun watchManagedTerminal(managed: ManagedTerminal): TerminationOutcome {
        val process = managed.process
        try {
            process.exitCode.join()
            managed.stdinClosed = true
            process.scope.coroutineContext.job.join()
            if (process is ManagedShellSession) {
                process.awaitRelease()
            } else {
                readExitCode(process, "terminal ${managed.terminalId.value}")
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val message = "Could not confirm exit cleanup for terminal ${managed.terminalId.value}; retaining registration: " +
                failure.safeClientAgentCause()
            ExecutorLogger.warn { message }
            return TerminationOutcome.Unconfirmed(message, failure)
        }
        withContext(NonCancellable) { evictTerminalIfSame(managed) }
        return TerminationOutcome.Confirmed
    }

    private suspend fun executeWriteTerminal(
        operation: EnvironmentOperation.WriteTerminal,
    ): EnvironmentOperationResult.WriteTerminalAccepted {
        val managed = processMutex.withLock { activeTerminals[operation.terminalId] }
        if (managed == null || !managed.handoff.await()) {
            throw ClientAgentToolException(
                code = "SHELL_NOT_REGISTERED",
                message = "Terminal ${operation.terminalId.value} does not exist or has exited",
            )
        }
        managed.ensureStdinOpen()
        var writeStarted = false
        try {
            managed.stdinMutex.withLock {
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

    private suspend fun executeReadTerminalOutput(
        operation: EnvironmentOperation.ReadTerminalOutput,
    ): EnvironmentOperationResult.TerminalOutputChunk {
        if (operation.observedTotal != null && operation.limit > TerminalOutputFollowChunkBytes) {
            throw ClientAgentToolException(
                code = TerminalOutputPullError.InvalidCursor,
                message = "Follow limit exceeds $TerminalOutputFollowChunkBytes bytes for ${operation.terminalId.value}",
            )
        }
        val envId = terminalReporting?.environmentId
            ?: return EnvironmentOperationResult.TerminalOutputChunk(status = TerminalOutputPullStatus.NotRetained)
        val snapshot = try {
            terminalOutputs.read(envId, operation)
        } catch (_: IllegalArgumentException) {
            throw ClientAgentToolException(
                code = TerminalOutputPullError.InvalidCursor,
                message = "Invalid terminal output cursor for ${operation.terminalId.value}",
            )
        } ?: return EnvironmentOperationResult.TerminalOutputChunk(status = TerminalOutputPullStatus.NotRetained)
        val slice = snapshot.slice ?: return EnvironmentOperationResult.TerminalOutputChunk(
            status = TerminalOutputPullStatus.OffsetOutOfRange,
            totalByteCount = snapshot.totalByteCount,
        )
        val seal = snapshot.seal
        return encodeTerminalOutputChunk(
            slice = slice,
            sealed = seal != null,
            sealIncomplete = seal?.incomplete == true,
        )
    }

    private suspend fun executeKillTerminal(
        operation: EnvironmentOperation.KillTerminal,
    ): EnvironmentOperationResult.KillTerminalAccepted {
        val managed = processMutex.withLock { activeTerminals[operation.terminalId] }
        if (managed != null) {
            when (val outcome = terminateManagedTerminal(managed, fromReporter = false)) {
                TerminationOutcome.Confirmed -> Unit
                is TerminationOutcome.Unconfirmed -> throw ClientAgentToolException(
                    code = "TERMINAL_KILL_UNCONFIRMED",
                    message = outcome.message,
                    cause = outcome.cause,
                )
            }
        }
        return EnvironmentOperationResult.KillTerminalAccepted
    }

    private suspend fun handleReporterGone(managed: ManagedTerminal) {
        when (val outcome = terminateManagedTerminal(managed, fromReporter = true)) {
            TerminationOutcome.Confirmed -> Unit
            is TerminationOutcome.Unconfirmed -> ExecutorLogger.warn {
                "Terminal ${managed.terminalId.value} termination after 410 Gone was not confirmed; " +
                    "retaining registration: ${outcome.message}"
            }
        }
    }

    private suspend fun terminateManagedTerminal(
        managed: ManagedTerminal,
        fromReporter: Boolean,
    ): TerminationOutcome {
        if (!managed.handoff.await()) return TerminationOutcome.Unconfirmed("Terminal handoff failed")
        var isLeader = false
        val attempt = processMutex.withLock {
            // A delayed 410 or disconnect snapshot must not affect a replacement with the same ref.
            if (activeTerminals[managed.terminalId] !== managed) return TerminationOutcome.Confirmed
            managed.activeTermination ?: run {
                if (!ownerScope.isActive) return TerminationOutcome.Unconfirmed("Client agent executor is closed")
                managed.stdinClosed = true
                isLeader = true
                CompletableDeferred<TerminationOutcome>().also { managed.activeTermination = it }
            }
        }
        if (isLeader) {
            // Start immediately, but keep ownership independent of the caller. Freeze can
            // synchronously notify observers. Neither it nor cancellation runs under processMutex.
            ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val outcome = try {
                    val process = managed.process
                    (process.stdout as? InteractiveStdout)?.freezeForTermination()
                    (process as? ManagedShellSession)?.requestTerminate()
                    // The legacy reporter releases ACK backpressure when it sees killed or stops.
                    managed.killed = true
                    if (!fromReporter) managed.reporterJob?.cancel()
                    if (process !is ManagedShellSession) process.stdout.releaseOutputBackpressure()
                    process.close()
                    checkNotNull(managed.lifecycleJob).await()
                } catch (cancelled: CancellationException) {
                    TerminationOutcome.Unconfirmed(
                        message = "Termination of terminal ${managed.terminalId.value} was cancelled before exit confirmation",
                        cause = cancelled,
                    )
                } catch (failure: Exception) {
                    TerminationOutcome.Unconfirmed(
                        message = "Could not confirm termination of terminal ${managed.terminalId.value}: ${failure.safeClientAgentCause()}",
                        cause = failure,
                    )
                }
                attempt.complete(outcome)
            }
        }
        // Keep the single in-flight termination running across a 3s observation timeout so retries
        // re-await the same attempt (never re-sending old signals) and late confirmation still evicts.
        return withTimeoutOrNull(ProcessShutdownWaitMillis) {
            attempt.await()
        } ?: TerminationOutcome.Unconfirmed(
            message = "Timed out waiting ${ProcessShutdownWaitMillis}ms for terminal ${managed.terminalId.value} to exit",
        )
    }

    private fun evictTerminalIfSameLocked(managed: ManagedTerminal) {
        if (activeTerminals[managed.terminalId] === managed) {
            activeTerminals.remove(managed.terminalId)
        }
    }

    private suspend fun evictTerminalIfSame(managed: ManagedTerminal) {
        processMutex.withLock {
            evictTerminalIfSameLocked(managed)
        }
    }

    private suspend fun executeRunOneShotCommand(
        operation: EnvironmentOperation.RunOneShotCommand,
    ): EnvironmentOperationResult.OneShotCommandOutput {
        require(operation.timeoutMillis > 0L) { "RunOneShotCommand.timeoutMillis must be positive" }
        require(operation.maxOutputBytes in 1..MaxOneShotOutputBytes) {
            "RunOneShotCommand.maxOutputBytes must be in 1..$MaxOneShotOutputBytes"
        }

        val resolvedWorkdir = pathResolver.resolveWorkingDirectory(operation.workingDirectory)
        return runOneShotCommand(
            timeoutMillis = operation.timeoutMillis,
            maxOutputBytes = operation.maxOutputBytes,
            start = {
                processClient.start(
                    ProcessCommand(
                        executable = operation.executable,
                        arguments = operation.arguments,
                        workingDirectory = resolvedWorkdir.physical,
                        environment = OneShotScrubbedEnv,
                    ),
                )
            },
            warn = { message ->
                if (oneShotWarning != null) oneShotWarning(message) else ExecutorLogger.warn { message }
            },
        )
    }

    private suspend fun executeApplyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): EnvironmentOperationResult.PatchApplied {
        val parsed = operation.patch.parsePatch()
        var needsWorkingDirectory = false
        for (hunk in parsed.hunks) {
            if (!pathResolver.isSelfContainedPath(hunk.path)) {
                needsWorkingDirectory = true
            }
            if (hunk is UpdateFileHunk) {
                val movePath = hunk.movePath
                if (movePath != null && !pathResolver.isSelfContainedPath(movePath)) {
                    needsWorkingDirectory = true
                }
            }
        }
        val resolvedWorkdirLogical = if (needsWorkingDirectory) {
            pathResolver.resolveWorkingDirectory(operation.workingDirectory).logical
        } else {
            null
        }
        val result = parsed.applyWith(
            DaemonPatchFilePort(
                pathResolver = pathResolver,
                workingDirectoryLogical = resolvedWorkdirLogical,
            ),
        )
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
        operation: EnvironmentOperation.InvokeEnvironmentHook,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult.HookInvoked {
        require(operation.command.isNotBlank()) { "InvokeEnvironmentHook.command must not be blank" }
        val workingDirectory = pathResolver.defaultWorkingDirectoryPhysical()
        var process: ProcessSession? = null
        return try {
            val exitCode = withTimeout(EnvironmentHookTimeout) {
                val shell = resolveDefaultHostCommandShell()
                val started = shellClient.launchShellCommand(
                    shell = shell,
                    command = operation.command,
                    workingDirectory = workingDirectory,
                    environment = injectedEnv,
                    tty = false,
                    login = false,
                )
                process = started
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
                process?.let { terminateAndAwaitProcess(it) }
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
        val managedShell = process as? ManagedShellSession
        if (managedShell == null) process.stdout.releaseOutputBackpressure()
        val closeFailure = try {
            process.close()
            null
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            IllegalStateException("Could not close $context", failure)
        }
        val exitCode = try {
            withTimeoutOrNull(ProcessShutdownWaitMillis) {
                try {
                    readExitCode(process, context)
                } finally {
                    process.scope.coroutineContext[Job]?.join()
                    managedShell?.awaitRelease()
                }
            } ?: error("Timed out waiting ${ProcessShutdownWaitMillis}ms for $context to exit")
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

private sealed interface TerminationOutcome {
    data object Confirmed : TerminationOutcome
    data class Unconfirmed(val message: String, val cause: Throwable? = null) : TerminationOutcome
}

private class TerminalMetadataBinding(
    val environmentId: EnvironmentId,
    val transport: TerminalMetadataTransport,
)

private class ManagedTerminal(
    val terminalId: ScriptRunRef,
    val process: ProcessSession,
    val dispatch: TerminalDispatch?,
) {
    val handoff = CompletableDeferred<Boolean>()
    val stdinMutex: Mutex = Mutex()

    @Volatile
    var killed: Boolean = false

    @Volatile
    var stdinClosed: Boolean = false

    var lifecycleJob: Deferred<TerminationOutcome>? = null

    var reporterJob: Job? = null

    var activeTermination: CompletableDeferred<TerminationOutcome>? = null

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

private fun mergeCleanupFailure(current: Throwable?, next: Throwable): Throwable {
    if (current == null) return next
    if (current !== next && current.suppressedExceptions.none { it === next } && next.suppressedExceptions.none { it === current }) {
        current.addSuppressed(next)
    }
    return current
}

private val EnvironmentHookTimeout = 10.seconds
private val ExecutorLogger = KotlinLogging.logger {}
private const val ProcessShutdownWaitMillis: Long = 3_000L
internal val OneShotScrubbedEnv: Map<String, String> = mapOf(
    "KODEX_BACKEND_TOKEN" to "",
    "KODEX_AGENT_TOKEN" to "",
    "KODEX_AGENT_ID" to "",
    "KODEX_INVOCATION_ID" to "",
    "KODEX_BACKEND_URL" to "",
)
