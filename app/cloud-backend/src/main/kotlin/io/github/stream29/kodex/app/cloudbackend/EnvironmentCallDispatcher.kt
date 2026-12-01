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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private const val CallChunkChannelCapacity: Int = 256
private const val CancelFrameSendTimeoutMillis: Long = 500L

internal class PendingCallHandle(
    val callId: ExecutionCallId,
    val environmentId: EnvironmentId,
    val generation: ConnectionGeneration,
    val deferred: CompletableDeferred<RemoteCallState> = CompletableDeferred(),
    val chunkChannel: Channel<EnvironmentControlFrame.CallChunk>?,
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
    onChunk: RemoteCallChunkListener?,
    invocationId: String?,
): RemoteCallState {
    val effectiveCallId = callId ?: ExecutionCallId("call_${UUID.randomUUID()}")
    val registration = synchronized(stateLock) {
        val state = tracker.beginCall(effectiveCallId, environmentId, operation)
        if (state !is RemoteCallState.Dispatched) {
            DispatchedCallRegistration(immediateState = state, liveSession = null, handle = null)
        } else {
            val live = liveSessions[environmentId]?.takeIf { it.generation == state.generation && !it.closed }
            if (live == null) {
                val reason = DisconnectReason.SocketClosed
                val terminated = tracker.detachConnection(
                    environmentId = environmentId,
                    generation = state.generation,
                    reason = reason,
                    message = disconnectedUnknownOutcomeMessage(environmentId, state.generation, reason),
                )
                val failed = terminated[effectiveCallId] ?: RemoteCallState.FailedDisconnectedUnknownOutcome(
                    generation = state.generation,
                    reason = reason,
                    message = disconnectedUnknownOutcomeMessage(environmentId, state.generation, reason),
                )
                DispatchedCallRegistration(immediateState = failed, liveSession = null, handle = null)
            } else {
                val handle = PendingCallHandle(
                    callId = effectiveCallId,
                    environmentId = environmentId,
                    generation = state.generation,
                    chunkChannel = if (onChunk != null) {
                        Channel(capacity = CallChunkChannelCapacity, onBufferOverflow = BufferOverflow.SUSPEND)
                    } else {
                        null
                    },
                )
                pendingCalls[effectiveCallId] = handle
                DispatchedCallRegistration(immediateState = state, liveSession = live, handle = handle)
            }
        }
    }

    val live = registration.liveSession ?: return registration.immediateState
    val handle = registration.handle ?: return registration.immediateState

    var issuedCliTokenId: String? = null
    val injectedEnv = if (operation is EnvironmentOperation.ExecCommand && agentId != null) {
        val issuedCliToken = withContext(tokenStore.ioDispatcher) {
            tokenStore.issueShortLivedAgentCliToken(
                agentId = agentId,
                environmentId = environmentId,
                ttl = config.agentCliTokenTtlSeconds.seconds,
            )
        }
        issuedCliTokenId = issuedCliToken.record.tokenId
        buildMap {
            val backendUrl = backendUrlProvider().trim()
            if (backendUrl.isNotEmpty()) put("KODEX_BACKEND_URL", backendUrl)
            put("KODEX_BACKEND_ID", backendInstanceId.value)
            put("KODEX_AGENT_ID", agentId.value.toString())
            if (!invocationId.isNullOrBlank()) put("KODEX_INVOCATION_ID", invocationId)
            put("KODEX_BACKEND_TOKEN", issuedCliToken.plaintextToken)
        }
    } else {
        emptyMap()
    }

    val dispatchFrame = EnvironmentControlFrame.DispatchCall(
        callId = effectiveCallId,
        generation = handle.generation,
        agentId = agentId,
        operation = operation,
        injectedEnv = injectedEnv,
    )

    var retainCliTokenForBackgroundShell = false
    try {
        return coroutineScope {
            val chunkJob = if (onChunk != null && handle.chunkChannel != null) {
                launch {
                    for (chunk in handle.chunkChannel) {
                        onChunk.onChunk(chunk)
                    }
                }
            } else {
                null
            }
            try {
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
                val terminal = handle.deferred.await()
                chunkJob?.join()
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
                        withContext(NonCancellable + tokenStore.ioDispatcher) {
                            runCatching { tokenStore.deleteAgentCliToken(bgTokenId) }
                        }
                    }
                }
                terminal
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    val cancelTarget = synchronized(stateLock) {
                        pendingCalls.remove(effectiveCallId)
                        val cancelGen = tracker.onCancelRequested(effectiveCallId)
                        val targetLive = cancelGen?.let { gen ->
                            liveSessions[environmentId]?.takeIf { it.generation == gen && !it.closed }
                        }
                        cancelGen to targetLive
                    }
                    handle.chunkChannel?.close()
                    chunkJob?.cancel()
                    val (cancelGen, targetLive) = cancelTarget
                    if (cancelGen != null && targetLive != null) {
                        val cancelFrame = EnvironmentControlFrame.CancelCall(
                            callId = effectiveCallId,
                            generation = cancelGen,
                            reason = cancel.message ?: "Cancelled by backend",
                        )
                        runCatching {
                            withTimeoutOrNull(CancelFrameSendTimeoutMillis) {
                                targetLive.outgoing.send(cancelFrame)
                            }
                        }
                    }
                }
                throw cancel
            }
        }
    } finally {
        if (!retainCliTokenForBackgroundShell) {
            issuedCliTokenId?.let { ephemeralTokenId ->
                withContext(NonCancellable + tokenStore.ioDispatcher) {
                    runCatching { tokenStore.deleteAgentCliToken(ephemeralTokenId) }
                }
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

        NotDispatchedReason.CapabilityUnsupported ->
            "FAILED_NOT_DISPATCHED: Environment '${environmentId.value}' does not support the required capability; " +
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
    is RemoteCallState.Streaming,
    is RemoteCallState.Cancelling,
    -> "Remote execution on environment '${environmentId.value}' ended in non-terminal state $state."
}

/**
 * Session-scoped remote execution gateway strictly bound to one [environmentId].
 *
 * Routes all side-effecting tool, filesystem, directory, context-discovery, local MCP, and
 * environment hook operations exclusively through [EnvironmentConnectionHub] to the bound
 * Environment Agent. Explicitly refuses to fall back to the Cloud host's local filesystem or shell.
 */
public class RemoteEnvironmentExecutionGateway(
    private val hub: EnvironmentConnectionHub,
    public val environmentId: EnvironmentId,
    public val agentId: AgentId? = null,
    public val invocationId: String? = null,
) {
    public suspend fun execCommand(
        operation: EnvironmentOperation.ExecCommand,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation, onChunk)

    public suspend fun writeStdin(
        operation: EnvironmentOperation.WriteStdin,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation, onChunk)

    public suspend fun readShellOutput(
        operation: EnvironmentOperation.ReadShellOutput,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    public suspend fun closeShellSession(
        operation: EnvironmentOperation.CloseShellSession,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput> = dispatchTyped(operation)

    public suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied> = dispatchTyped(operation)

    public suspend fun readMedia(
        operation: EnvironmentOperation.ReadMedia,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.MediaRead> = dispatchTyped(operation, onChunk)

    public suspend fun validateDirectory(
        operation: EnvironmentOperation.ValidateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryValidation> = dispatchTyped(operation)

    public suspend fun listDirectories(
        operation: EnvironmentOperation.ListDirectories,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryListing> = dispatchTyped(operation)

    public suspend fun evaluateContextPaths(
        operation: EnvironmentOperation.EvaluateContextPaths,
    ): RemoteExecutionResult<EnvironmentOperationResult.ContextPathsEvaluated> = dispatchTyped(operation)

    public suspend fun scanEnvironmentContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned> = dispatchTyped(operation)

    public suspend fun listLocalMcpServers(): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers> =
        dispatchTyped(EnvironmentOperation.ListLocalMcpServers)

    public suspend fun listLocalMcpTools(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpTools> =
        dispatchTyped(EnvironmentOperation.ListLocalMcpTools(serverName = serverName))

    public suspend fun callLocalMcpTool(
        serverName: String,
        toolName: String,
        argumentsJson: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpToolResult> =
        dispatchTyped(EnvironmentOperation.CallLocalMcpTool(serverName, toolName, argumentsJson))

    public suspend fun reconnectLocalMcpServer(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers> =
        dispatchTyped(EnvironmentOperation.ReconnectLocalMcpServer(serverName = serverName))

    public suspend fun invokeEnvironmentHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked> = dispatchTyped(operation)

    private suspend inline fun <reified T : EnvironmentOperationResult> dispatchTyped(
        operation: EnvironmentOperation,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<T> {
        val state = hub.dispatchCall(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            onChunk = onChunk,
            invocationId = invocationId,
        )
        return when (state) {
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
    }
}
