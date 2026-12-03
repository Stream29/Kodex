package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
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

internal data class BackgroundShellKey(
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val sessionId: Int,
)

internal fun disconnectedUnknownOutcomeMessage(
    environmentId: EnvironmentId,
    generation: ConnectionGeneration,
    reason: DisconnectReason,
): String =
    "Remote environment '${environmentId.value}' disconnected after dispatch " +
        "(generation $generation, reason=$reason); side effects may have occurred."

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
                "Environment '${environmentId.value}' has no active connection.",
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
                            "The remote MCP dispatch queue is unavailable.",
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
    var retainCliTokenForBackgroundShell = false

    try {
        val injectedEnv = if (operation is EnvironmentOperation.ExecCommand && agentId != null) {
            val issuedCli = agentCliRegistry.issue(
                hostKey = AgentCliHostKey(
                    agentId = agentId,
                    invocationId = invocationId.orEmpty(),
                    environmentId = environmentId,
                    connectionGeneration = handle.generation,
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
            val sent = try {
                live.outgoing.send(dispatchFrame)
                true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                false
            }
            if (!sent) {
                detachSession(live, DisconnectReason.SocketClosed)
            }
        }
        val terminal = handle.deferred.await()
        val shellResult = (terminal as? RemoteCallState.Succeeded)?.result as? EnvironmentOperationResult.ShellOutput
        if (issuedCliTokenId != null && shellResult != null && shellResult.running && shellResult.sessionId != null) {
            val bgKey = BackgroundShellKey(environmentId, handle.generation, shellResult.sessionId!!)
            val stillLive = synchronized(stateLock) {
                val active = liveSessions[environmentId]?.let { it === live && !it.closed } == true
                if (active) backgroundShellCliTokens[bgKey] = issuedCliTokenId
                active
            }
            retainCliTokenForBackgroundShell = stillLive
        } else if (operation is EnvironmentOperation.WriteStdin && shellResult != null && !shellResult.running) {
            val finishedSessionId = shellResult.sessionId ?: operation.sessionId
            val bgKey = BackgroundShellKey(environmentId, handle.generation, finishedSessionId)
            val bgTokenId = synchronized(stateLock) { backgroundShellCliTokens.remove(bgKey) }
            if (bgTokenId != null) {
                agentCliRegistry.revokeByCredentialId(bgTokenId)
            }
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
                        reason = cancel.message ?: "Cancelled by backend",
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
        if (!retainCliTokenForBackgroundShell) {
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
                "command was NOT dispatched and no side effects occurred. (${state.message})"

        NotDispatchedReason.ConcurrencyLimitReached ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' reached its concurrency limit; " +
                "command was NOT dispatched and no side effects occurred. (${state.message})"

        NotDispatchedReason.DuplicateCallId ->
            "FAILED_NOT_DISPATCHED: Duplicate execution call ID rejected before dispatch on environment " +
                "'${environmentId.value}'; no side effects occurred. (${state.message})"
    }

    is RemoteCallState.FailedDisconnectedUnknownOutcome ->
        "FAILED_DISCONNECTED_UNKNOWN_OUTCOME: Environment '${environmentId.value}' disconnected after dispatch " +
            "(generation ${state.generation}, reason=${state.reason}); side effects MAY have occurred. " +
            "Do not assume the action did not happen."

    is RemoteCallState.FailedToolError ->
        "FAILED_TOOL_ERROR: Remote execution failed on environment '${environmentId.value}'" +
            "${state.code?.let { " [$it]" }.orEmpty()}: ${state.message}"

    is RemoteCallState.CancelledByBackend ->
        "CANCELLED_BY_BACKEND: Remote execution on environment '${environmentId.value}' was cancelled" +
            "${state.reason?.let { " ($it)" }.orEmpty()}; side effects may have occurred before cancellation completed."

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
    public suspend fun execCommand(
        operation: EnvironmentOperation.ExecCommand,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    internal suspend fun execCommandWithSession(
        operation: EnvironmentOperation.ExecCommand,
    ): Pair<RemoteExecutionResult<EnvironmentOperationResult.ShellOutput>, LiveAgentSession?> =
        dispatchTypedWithSession(operation, exactSession = null)

    public suspend fun writeStdin(
        operation: EnvironmentOperation.WriteStdin,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    internal suspend fun writeStdinOnSession(
        session: LiveAgentSession,
        operation: EnvironmentOperation.WriteStdin,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTypedWithSession<EnvironmentOperationResult.ShellOutput>(operation, exactSession = session).first

    public suspend fun readShellOutput(
        operation: EnvironmentOperation.ReadShellOutput,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    internal suspend fun readShellOutputOnSession(
        session: LiveAgentSession,
        operation: EnvironmentOperation.ReadShellOutput,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTypedWithSession<EnvironmentOperationResult.ShellOutput>(operation, exactSession = session).first

    public suspend fun closeShellSession(
        operation: EnvironmentOperation.CloseShellSession,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    internal suspend fun closeShellSessionOnSession(
        session: LiveAgentSession,
        operation: EnvironmentOperation.CloseShellSession,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> =
        dispatchTypedWithSession<EnvironmentOperationResult.ShellOutput>(operation, exactSession = session).first

    public suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied> = dispatchTyped(operation)

    public suspend fun readMedia(
        operation: EnvironmentOperation.ReadMedia,
    ): RemoteExecutionResult<EnvironmentOperationResult.MediaRead> = dispatchTyped(operation)

    public suspend fun validateDirectory(
        operation: EnvironmentOperation.ValidateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryValidation> = dispatchTyped(operation)

    public suspend fun listDirectories(
        operation: EnvironmentOperation.ListDirectories,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryListing> = dispatchTyped(operation)

    public suspend fun scanEnvironmentContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned> = dispatchTyped(operation)

    public suspend fun invokeEnvironmentHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked> = dispatchTyped(operation)

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTyped(
        operation: EnvironmentOperation,
    ): RemoteExecutionResult<T> = dispatchTypedWithSession<T>(operation, exactSession = null).first

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTypedWithSession(
        operation: EnvironmentOperation,
        exactSession: LiveAgentSession?,
    ): Pair<RemoteExecutionResult<T>, LiveAgentSession?> {
        val outcome = hub.dispatchCallWithSession(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            invocationId = invocationId,
            exactSession = exactSession,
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
        return result to outcome.liveSession
    }
}
