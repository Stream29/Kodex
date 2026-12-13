package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private const val CancelFrameSendTimeoutMillis: Long = 500L

internal class PendingCallHandle(
    val ownerSession: LiveAgentSession,
    val callId: ExecutionCallId,
    val generation: ConnectionGeneration,
    val deferred: CompletableDeferred<RemoteCallState> = CompletableDeferred(),
    var cancelling: Boolean = false,
)

internal data class DispatchedCallOutcome(
    val state: RemoteCallState,
    val liveSession: LiveAgentSession?,
)

private data class DispatchedCallRegistration(
    val immediateState: RemoteCallState,
    val liveSession: LiveAgentSession?,
    val handle: PendingCallHandle?,
)

internal suspend fun EnvironmentConnectionHub.executeDispatchCall(
    environmentId: EnvironmentId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    callId: ExecutionCallId?,
    invocationId: String?,
    exactSession: LiveAgentSession?,
    stdioAdmission: StdioMcpDispatchAdmission? = null,
): DispatchedCallOutcome {
    currentCoroutineContext().ensureActive()
    val effectiveCallId = callId ?: ExecutionCallId("call_${UUID.randomUUID()}")
    val isStdio = operation is EnvironmentOperation.McpCallTool || operation is EnvironmentOperation.McpReconnect
    val registration = synchronized(stateLock) {
        val live = if (exactSession != null) {
            if (!exactSession.closed && liveSessions[environmentId] === exactSession) exactSession else null
        } else {
            liveSessions[environmentId]?.takeIf { !it.closed }
        }
        fun notDispatched(reason: NotDispatchedReason, message: String): DispatchedCallRegistration {
            val failed = RemoteCallState.FailedNotDispatched(reason, message)
            recordTerminalCallStateLocked(effectiveCallId, failed)
            return DispatchedCallRegistration(immediateState = failed, liveSession = null, handle = null)
        }
        when {
            live == null -> notDispatched(
                NotDispatchedReason.EnvironmentOffline,
                exactSession?.let { it.disconnect?.describe(environmentId, it.generation) }
                    ?: "Environment '${environmentId.value}' has no active connection.",
            )
            isStdio && (stdioAdmission == null || !stdioMcp.admitsLocked(live, stdioAdmission)) -> notDispatched(
                NotDispatchedReason.EnvironmentOffline,
                "The remote MCP server is unavailable or its configuration or catalog has changed.",
            )
            effectiveCallId in live.pendingCalls -> {
                val failed = RemoteCallState.FailedNotDispatched(
                    reason = NotDispatchedReason.DuplicateCallId,
                    message = "Call ID '${effectiveCallId.value}' is already active on '${environmentId.value}'.",
                )
                DispatchedCallRegistration(immediateState = failed, liveSession = null, handle = null)
            }
            live.pendingCalls.size >= live.maxConcurrentCalls -> notDispatched(
                NotDispatchedReason.ConcurrencyLimitReached,
                "Environment '${environmentId.value}' reached its concurrency limit (${live.maxConcurrentCalls}).",
            )
            else -> {
                if (isStdio) {
                    // Order admission and enqueue against config sync on the same socket.
                    // Never suspend here: a full mailbox must not allow a call to sneak
                    // onto the wire after a revision for a different configuration.
                    val sent = live.outgoing.trySend(
                        EnvironmentControlFrame.DispatchCall(
                            callId = effectiveCallId,
                            generation = live.generation,
                            agentId = agentId,
                            operation = operation,
                        ),
                    )
                    if (sent.isFailure) {
                        return@synchronized notDispatched(
                            if (sent.isClosed) NotDispatchedReason.EnvironmentOffline
                            else NotDispatchedReason.ConcurrencyLimitReached,
                            sent.exceptionOrNull()?.let { "The remote MCP dispatch queue closed: ${it.businessDiagnostic()}" }
                                ?: "The remote MCP dispatch queue is full.",
                        )
                    }
                }
                val handle = PendingCallHandle(
                    ownerSession = live,
                    callId = effectiveCallId,
                    generation = live.generation,
                )
                live.pendingCalls[effectiveCallId] = handle
                DispatchedCallRegistration(
                    immediateState = RemoteCallState.Dispatched(live.generation),
                    liveSession = live,
                    handle = handle,
                )
            }
        }
    }

    val live = registration.liveSession ?: return DispatchedCallOutcome(registration.immediateState, null)
    val handle = registration.handle ?: return DispatchedCallOutcome(registration.immediateState, null)

    var issuedCliTokenId: String? = null
    var frameSendAttempted = isStdio
    var retainCliTokenForTerminal = false

    try {
        val injectedEnv = if (operation is EnvironmentOperation.SpawnTerminal && agentId != null) {
            val issuedCli = agentCliRegistry.issue(
                hostKey = AgentCliHostKey(
                    agentId = agentId,
                    invocationId = invocationId.orEmpty(),
                    environmentId = environmentId,
                    connectionGeneration = null,
                    terminalId = operation.terminalId,
                ),
                ttl = config.agentCliTokenTtlSeconds.seconds,
            )
            issuedCliTokenId = issuedCli.credentialId
            buildMap {
                val backendUrl = backendUrlProvider().trim()
                if (backendUrl.isNotEmpty()) put("KODEX_BACKEND_URL", backendUrl)
                put("KODEX_BACKEND_ID", backendInstanceId.value)
                put("KODEX_AGENT_ID", agentId.value.toString())
                if (!invocationId.isNullOrBlank()) put("KODEX_INVOCATION_ID", invocationId)
                put("KODEX_BACKEND_TOKEN", issuedCli.plaintextToken)
            }
        } else {
            emptyMap()
        }

        if (!isStdio) {
            val dispatchFrame = EnvironmentControlFrame.DispatchCall(
                callId = effectiveCallId,
                generation = handle.generation,
                agentId = agentId,
                operation = operation,
                injectedEnv = injectedEnv,
            )

            frameSendAttempted = true
            try {
                live.outgoing.send(dispatchFrame)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                detachSession(live, DisconnectReason.SocketClosed, "Dispatch send failed: ${failure.businessDiagnostic()}")
            }
        }
        val terminal = handle.deferred.await()
        if (operation is EnvironmentOperation.SpawnTerminal && issuedCliTokenId != null) {
            // Keep terminal-scoped AgentCli credentials alive across short WS disconnects.
            // They are revoked explicitly on terminal exit, kill, spawn rollback, env revoke, or TTL.
            retainCliTokenForTerminal = terminal is RemoteCallState.Succeeded ||
                terminal is RemoteCallState.FailedDisconnectedUnknownOutcome
        }
        return DispatchedCallOutcome(terminal, live)
    } catch (cancel: CancellationException) {
        withContext(NonCancellable) {
            if (!frameSendAttempted) {
                // Pre-send cancellation: roll back concurrency slot immediately.
                synchronized(stateLock) {
                    if (live.pendingCalls[effectiveCallId] === handle) {
                        live.pendingCalls.remove(effectiveCallId)
                    }
                }
            } else {
                // Once a frame may have been sent, HOLD the concurrency slot until terminal
                // CallResult or socket detach; mark handle cancelling and send CancelCall.
                val shouldSendCancel = synchronized(stateLock) {
                    val active = live.pendingCalls[effectiveCallId] === handle && !live.closed
                    if (active) {
                        handle.cancelling = true
                    }
                    active
                }
                if (shouldSendCancel) {
                    val cancelFrame = EnvironmentControlFrame.CancelCall(
                        callId = effectiveCallId,
                        generation = handle.generation,
                        reason = cancel.message?.protectEnvironmentDiagnostic() ?: "Cancelled by backend",
                    )
                    runCatching {
                        withTimeoutOrNull(CancelFrameSendTimeoutMillis) {
                            live.outgoing.send(cancelFrame)
                        }
                    }
                }
            }
        }
        throw cancel
    } catch (failure: Throwable) {
        if (!frameSendAttempted) {
            synchronized(stateLock) {
                if (live.pendingCalls[effectiveCallId] === handle) {
                    live.pendingCalls.remove(effectiveCallId)
                }
            }
        }
        throw failure
    } finally {
        if (!retainCliTokenForTerminal) {
            issuedCliTokenId?.let { ephemeralCredentialId ->
                agentCliRegistry.revokeByCredentialId(ephemeralCredentialId)
            }
        }
    }
}

/**
 * Formats an explicit Agent-facing error message for a non-succeeded [RemoteCallState], clearly
 * distinguishing [RemoteCallState.FailedNotDispatched] (no side effects occurred) from
 * [RemoteCallState.FailedDisconnectedUnknownOutcome] (side effects may have occurred).
 */
public fun formatRemoteCallFailureForAgent(
    environmentId: EnvironmentId,
    state: RemoteCallState,
): String = when (state) {
    is RemoteCallState.FailedNotDispatched -> when (state.reason) {
        NotDispatchedReason.EnvironmentOffline ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' is offline/unavailable; " +
                "command was NOT dispatched and no side effects occurred. (${state.message.protectEnvironmentDiagnostic()})"

        NotDispatchedReason.ConcurrencyLimitReached ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' reached its concurrency limit; " +
                "command was NOT dispatched and no side effects occurred. (${state.message.protectEnvironmentDiagnostic()})"

        NotDispatchedReason.DuplicateCallId ->
            "FAILED_NOT_DISPATCHED: Duplicate execution call ID rejected before dispatch on environment " +
                "'${environmentId.value}'; no side effects occurred. (${state.message.protectEnvironmentDiagnostic()})"
    }

    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
        "FAILED_DISCONNECTED_UNKNOWN_OUTCOME: Environment '${environmentId.value}' disconnected after dispatch " +
            "(generation ${state.generation.value}, reason=${state.reason}); side effects MAY have occurred. " +
            "Do not assume the action did not happen. ${state.message.protectEnvironmentDiagnostic()}"

    is RemoteCallState.FailedToolError ->
        "FAILED_TOOL_ERROR: Remote execution failed on environment '${environmentId.value}'" +
            "${state.code?.let { " [${it.protectEnvironmentDiagnostic()}]" }.orEmpty()}: ${state.message.protectEnvironmentDiagnostic()}"

    is RemoteCallState.CancelledByBackend ->
        "CANCELLED_BY_BACKEND: Remote execution on environment '${environmentId.value}' was cancelled" +
            "${state.reason?.let { " (${it.protectEnvironmentDiagnostic()})" }.orEmpty()}; " +
            "side effects may have occurred before cancellation completed."

    is RemoteCallState.Succeeded ->
        "Remote execution on environment '${environmentId.value}' succeeded."

    RemoteCallState.PendingDispatch,
    is RemoteCallState.Dispatched,
    is RemoteCallState.Cancelling,
    -> "Remote execution on environment '${environmentId.value}' ended in non-terminal state $state."
}

/**
 * Session-scoped remote execution gateway strictly bound to one [environmentId].
 *
 * Routes all side-effecting tool, filesystem, directory, context-discovery, and environment hook
 * operations exclusively through [EnvironmentConnectionHub] to the bound Environment Agent.
 * Explicitly refuses to fall back to the Cloud host's local filesystem or shell.
 */
public class RemoteEnvironmentExecutionGateway(
    internal val hub: EnvironmentConnectionHub,
    public val environmentId: EnvironmentId,
    public val agentId: AgentId? = null,
    public val invocationId: String? = null,
) {
    public suspend fun spawnTerminal(
        operation: EnvironmentOperation.SpawnTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.SpawnTerminalStarted> = dispatchTyped(operation)

    public suspend fun writeTerminal(
        operation: EnvironmentOperation.WriteTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.WriteTerminalAccepted> = dispatchTyped(operation)

    public suspend fun killTerminal(
        operation: EnvironmentOperation.KillTerminal,
    ): RemoteExecutionResult<EnvironmentOperationResult.KillTerminalAccepted> = dispatchTyped(operation)

    public suspend fun runOneShotCommand(
        operation: EnvironmentOperation.RunOneShotCommand,
    ): RemoteExecutionResult<EnvironmentOperationResult.OneShotCommandOutput> = dispatchTyped(operation)

    public suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied> = dispatchTyped(operation)

    public suspend fun statFile(
        operation: EnvironmentOperation.StatFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun listDirectory(
        operation: EnvironmentOperation.ListDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryEntries> = dispatchTyped(operation)

    public suspend fun createDirectory(
        operation: EnvironmentOperation.CreateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun moveFile(
        operation: EnvironmentOperation.MoveFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileStat> = dispatchTyped(operation)

    public suspend fun deleteFile(
        operation: EnvironmentOperation.DeleteFile,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileDeleted> = dispatchTyped(operation)

    public suspend fun openFileLocally(
        operation: EnvironmentOperation.OpenFileLocally,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalFileOpened> = dispatchTyped(operation)

    /**
     * Streams provisional bytes into [sink], which may use its buffer only until it returns.
     * Commit the result only after this function returns [EnvironmentOperationResult.FileReadOutcome.Completed].
     */
    public suspend fun readFileStream(
        path: String,
        workingDirectory: String? = null,
        offset: Long = 0,
        length: Long? = null,
        maxBytes: Long? = null,
        ifMatchSha256: String? = null,
        sink: suspend (buffer: ByteArray, size: Int) -> Unit,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileReadOutcome> {
        require(offset >= 0 && (length == null || length >= 0)) { "Invalid file read range." }
        return hub.fileTransfers.openReadStream(
            environmentId = environmentId,
            maxBytes = listOfNotNull(length, maxBytes).minOrNull(),
            dispatch = { slot ->
                dispatchTyped<EnvironmentOperationResult.FileReadOutcome>(
                    EnvironmentOperation.ReadFile(path, workingDirectory, slot.transferId, offset, length, maxBytes, ifMatchSha256),
                    slot.callId,
                )
            },
            sink = sink,
        )
    }

    public suspend fun readFileBytes(
        path: String,
        maxBytes: Long,
        workingDirectory: String? = null,
        offset: Long = 0,
        length: Long? = null,
        ifMatchSha256: String? = null,
    ): RemoteExecutionResult<RemoteFileBytes> = hub.fileTransfers.readBytesBounded(maxBytes) { sink ->
        readFileStream(path, workingDirectory, offset, length, maxBytes, ifMatchSha256, sink)
    }

    /** [source] is opened only once the authenticated daemon requests a body; this call owns it. */
    public suspend fun writeFileStream(
        path: String,
        condition: FileWriteCondition,
        workingDirectory: String? = null,
        createParents: Boolean = false,
        maxBytes: Long? = null,
        source: suspend () -> ByteReadChannel,
    ): RemoteExecutionResult<EnvironmentOperationResult.FileWriteOutcome> = hub.fileTransfers.openWriteStream(
        environmentId = environmentId,
        maxBytes = maxBytes,
        dispatch = { slot ->
            dispatchTyped<EnvironmentOperationResult.FileWriteOutcome>(
                EnvironmentOperation.WriteFile(path, workingDirectory, slot.transferId, condition, createParents, maxBytes),
                slot.callId,
            )
        },
        source = source,
    )

    public suspend fun writeFileBytes(
        path: String,
        bytes: ByteArray,
        condition: FileWriteCondition,
        workingDirectory: String? = null,
        createParents: Boolean = false,
        maxBytes: Long = bytes.size.toLong(),
    ): RemoteExecutionResult<EnvironmentOperationResult.FileWriteOutcome> = hub.fileTransfers.writeBytes(bytes, maxBytes) { source ->
        writeFileStream(path, condition, workingDirectory, createParents, maxBytes, source)
    }

    public suspend fun scanEnvironmentContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned> = dispatchTyped(operation)

    public suspend fun invokeEnvironmentHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked> = dispatchTyped(operation)

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTyped(
        operation: EnvironmentOperation,
        callId: ExecutionCallId? = null,
    ): RemoteExecutionResult<T> {
        val outcome = hub.dispatchCallWithSession(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            invocationId = invocationId,
            callId = callId,
        )
        val result: RemoteExecutionResult<T> = when (val state = outcome.state) {
            is RemoteCallState.Succeeded -> {
                val typed = state.result as? T
                if (typed != null) {
                    RemoteExecutionResult.Success(typed)
                } else {
                    val mismatch = RemoteCallState.FailedToolError(
                        message = "Environment '${environmentId.value}' returned unexpected result type " +
                            "${state.result::class.simpleName} for ${operation::class.simpleName}.",
                        code = "RESULT_TYPE_MISMATCH",
                    )
                    RemoteExecutionResult.Failure(
                        state = mismatch,
                        environmentId = environmentId,
                        agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, mismatch),
                    )
                }
            }
            else -> RemoteExecutionResult.Failure(
                state = state,
                environmentId = environmentId,
                agentFacingMessage = formatRemoteCallFailureForAgent(environmentId, state),
            )
        }
        return result
    }
}
