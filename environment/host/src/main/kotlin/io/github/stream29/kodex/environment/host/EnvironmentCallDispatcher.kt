package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val dispatcherLogger = KotlinLogging.logger {}

internal class PendingCallHandle(
    val ownerSession: LiveAgentSession,
    val callId: ExecutionCallId,
    val generation: ConnectionGeneration,
    val deferred: CompletableDeferred<RemoteCallState> = CompletableDeferred(),
)

internal data class DispatchedCallOutcome(
    val state: RemoteCallState,
    val liveSession: LiveAgentSession?,
)

internal suspend fun EnvironmentChannel.executeDispatchCall(
    environmentId: EnvironmentId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    callId: ExecutionCallId?,
    invocationId: String?,
    exactSession: LiveAgentSession?,
    stdioAdmission: StdioMcpDispatchAdmission? = null,
    admitRelay: (suspend () -> Boolean)? = null,
): DispatchedCallOutcome {
    currentCoroutineContext().ensureActive()
    val effectiveCallId = callId ?: ExecutionCallId("call_${UUID.randomUUID()}")
    val isStdio = operation is EnvironmentOperation.McpCallTool || operation is EnvironmentOperation.McpReconnect
    fun offline(message: String) = DispatchedCallOutcome(
        RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, message), null,
    )

    // Bind once. A relay consumer always supplies its exact socket and must never route again.
    val owner = if (exactSession == null) {
        owners.current(environmentId) ?: return offline("Environment '${environmentId.value}' has no active connection.")
    } else null
    if (owner != null && owner.replicaId != replicaId) {
        if (isStdio && stdioAdmission?.generation != owner.generation) {
            return offline("The remote MCP server is unavailable or its configuration has changed.")
        }
        return DispatchedCallOutcome(
            relayEnvironmentCommand(environmentId, owner, effectiveCallId, operation, agentId, invocationId, stdioAdmission),
            null,
        )
    }

    fun resolveActiveSessionLocked(): Pair<LiveAgentSession?, RemoteCallState.FailedNotDispatched?> {
        val live = if (exactSession != null) {
            if (!exactSession.closed && liveSessions[environmentId] === exactSession) exactSession else null
        } else {
            liveSessions[environmentId]?.takeIf { !it.closed && it.generation == owner?.generation }
        }
        return when {
            live == null -> null to RemoteCallState.FailedNotDispatched(
                NotDispatchedReason.EnvironmentOffline,
                exactSession?.let { it.disconnect?.describe(environmentId, it.generation) }
                    ?: "Environment '${environmentId.value}' has no active connection.",
            )
            isStdio && (stdioAdmission == null || !admitStdio(live.environmentId, stdioAdmission, operation)) -> null to RemoteCallState.FailedNotDispatched(
                NotDispatchedReason.EnvironmentOffline,
                "The remote MCP server is unavailable or its configuration or catalog has changed.",
            )
            else -> live to null
        }
    }

    val initialSession = synchronized(stateLock) {
        val (live, failed) = resolveActiveSessionLocked()
        if (failed != null) return DispatchedCallOutcome(failed, null)
        checkNotNull(live)
    }

    var issuedCliTokenId: String? = null
    var registeredHandle: PendingCallHandle? = null
    var retainCliTokenForTerminal = false

    try {
        val injectedEnv = if (operation is EnvironmentOperation.SpawnTerminal && agentId != null) {
            val injected = injector.inject(environmentId, operation, agentId, invocationId)
            issuedCliTokenId = injected.credentialId
            injected.variables
        } else {
            emptyMap()
        }

        val dispatchFrame = EnvironmentControlFrame.DispatchCall(
            callId = effectiveCallId,
            generation = initialSession.generation,
            agentId = agentId,
            operation = operation,
            injectedEnv = injectedEnv,
        )
        val frameBytes = estimateControlFrameBytes(dispatchFrame)

        while (registeredHandle == null) {
            if (!initialSession.outgoing.awaitControlCapacity(frameBytes)) {
                val diagnostic = synchronized(stateLock) {
                    initialSession.disconnect?.describe(environmentId, initialSession.generation)
                        ?: "Environment '${environmentId.value}' has no active connection."
                }
                return DispatchedCallOutcome(
                    RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, diagnostic),
                    null,
                )
            }
            // Capacity waits and credential issuance can outlive the generation or queue deadline.
            val admitted = admitRelay?.invoke() ?: (owners.current(environmentId)?.generation == initialSession.generation)
            if (!admitted) return offline("Environment '${environmentId.value}' dispatch expired or connection changed.")
            currentCoroutineContext().ensureActive()
            val rejected = synchronized(stateLock) {
                val (live, failed) = resolveActiveSessionLocked()
                if (failed != null) return@synchronized failed
                if (live !== initialSession) {
                    return@synchronized RemoteCallState.FailedNotDispatched(
                        NotDispatchedReason.EnvironmentOffline,
                        initialSession.disconnect?.describe(environmentId, initialSession.generation)
                            ?: "Environment '${environmentId.value}' connection changed before dispatch.",
                    )
                }
                check(effectiveCallId !in live.pendingCalls) {
                    "Call ID '${effectiveCallId.value}' is already active on '${environmentId.value}'."
                }
                // Order admission, config sync, and DispatchCall enqueue on controlOutgoing
                // atomically under stateLock without ever suspending while holding the lock.
                when (live.outgoing.tryEnqueueControl(dispatchFrame, frameBytes)) {
                    ControlEnqueueResult.Enqueued -> {
                        val handle = PendingCallHandle(
                            ownerSession = live,
                            callId = effectiveCallId,
                            generation = live.generation,
                        )
                        live.pendingCalls[effectiveCallId] = handle
                        registeredHandle = handle
                        null
                    }
                    ControlEnqueueResult.Closed -> RemoteCallState.FailedNotDispatched(
                        NotDispatchedReason.EnvironmentOffline,
                        live.disconnect?.describe(environmentId, live.generation)
                            ?: "Environment '${environmentId.value}' has no active connection.",
                    )
                    ControlEnqueueResult.NeedSpace -> null
                }
            }
            if (rejected != null) return DispatchedCallOutcome(rejected, null)
        }

        val handle = checkNotNull(registeredHandle)
        logCallLifecycleDebug(dispatcherLogger) {
            "Dispatched environment call: env='${environmentId.safeDiagnosticId()}' " +
                "generation=${handle.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                "operationType=${operation.diagnosticTypeName()}"
        }
        val terminal = handle.deferred.await()
        logCallLifecycleDebug(dispatcherLogger) {
            "Consumed environment call result: env='${environmentId.safeDiagnosticId()}' " +
                "generation=${handle.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                "operationType=${operation.diagnosticTypeName()} state=${terminal.diagnosticTypeName()}"
        }
        if (operation is EnvironmentOperation.SpawnTerminal && issuedCliTokenId != null) {
            // Keep terminal-scoped AgentCli credentials alive across short WS disconnects.
            // They are revoked explicitly on terminal exit, kill, spawn rollback, env revoke, or TTL.
            retainCliTokenForTerminal = terminal is RemoteCallState.Succeeded ||
                terminal is RemoteCallState.FailedDisconnectedUnknownOutcome
        }
        return DispatchedCallOutcome(terminal, initialSession)
    } catch (cancel: CancellationException) {
        withContext(NonCancellable) {
            val handle = registeredHandle
            val callerCancelled = admitRelay == null || cancel is RelayCallerCancelled
            if (handle != null) {
                var removedFromPending = false
                var unsent = false
                val shouldSendCancel = synchronized(stateLock) {
                    if (initialSession.pendingCalls[effectiveCallId] === handle && !initialSession.closed) {
                        initialSession.pendingCalls.remove(effectiveCallId)
                        removedFromPending = true
                        unsent = initialSession.outgoing.removeUnsentDispatch(effectiveCallId)
                        // The socket pump may stop before detachSession classifies in-flight calls.
                        retainCliTokenForTerminal = !unsent && !callerCancelled
                        !unsent && callerCancelled
                    } else {
                        retainCliTokenForTerminal = !callerCancelled
                        false
                    }
                }
                val cancelSent = if (shouldSendCancel) {
                    initialSession.outgoing.enqueuePriorityControl(
                        EnvironmentControlFrame.CancelCall(
                            callId = effectiveCallId,
                            generation = handle.generation,
                            reason = cancel.message?.protectEnvironmentDiagnostic() ?: "Cancelled by backend",
                        ),
                    )
                } else {
                    false
                }
                if (removedFromPending) {
                    logCallLifecycleDebug(dispatcherLogger) {
                        "Removed pending environment call: env='${environmentId.safeDiagnosticId()}' " +
                            "generation=${handle.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                            "reason=${if (callerCancelled) "caller_cancelled" else "relay_cancelled"} " +
                            "unsent=$unsent cancelSent=$cancelSent"
                    }
                }
            }
            logCallLifecycleDebug(dispatcherLogger) {
                "Consumed environment call cancellation: env='${environmentId.safeDiagnosticId()}' " +
                    "generation=${initialSession.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                    "operationType=${operation.diagnosticTypeName()} callerCancelled=$callerCancelled " +
                    "dispatched=${handle != null}"
            }
        }
        throw cancel
    } finally {
        if (!retainCliTokenForTerminal) {
            issuedCliTokenId?.let { ephemeralCredentialId ->
                withContext(NonCancellable) {
                    withTimeout(config.deadTimeoutMillis) {
                        injector.revokeCredential(ephemeralCredentialId)
                    }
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
                "command was NOT dispatched and no side effects occurred. (${state.message.protectEnvironmentDiagnostic()})"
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
}
