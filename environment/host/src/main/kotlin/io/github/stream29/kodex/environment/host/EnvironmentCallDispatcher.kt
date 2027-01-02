package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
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
    val relayKey: String? = null,
) {
    // Under stateLock: cancellation can reach a relay before its deferred is completed.
    var unsentOnDetach = false
}

internal class EnqueuedDispatch(
    val live: LiveAgentSession,
    val handle: PendingCallHandle,
    val operationType: String,
    val isSpawnTerminal: Boolean,
    val issuedCliTokenId: String?,
)

internal sealed interface EnqueueDispatchResult {
    data class Enqueued(val dispatch: EnqueuedDispatch) : EnqueueDispatchResult
    data class NotDispatched(val state: RemoteCallState.FailedNotDispatched) : EnqueueDispatchResult
}

internal suspend fun EnvironmentChannel.executeDispatchCall(
    environmentId: EnvironmentId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    callId: ExecutionCallId?,
    invocationId: String?,
    exactSession: LiveAgentSession?,
    stdioAdmission: StdioMcpDispatchAdmission? = null,
    relayKey: String? = null,
    admitRelay: (suspend () -> Boolean)? = null,
    expectedGeneration: ConnectionGeneration? = null,
): RemoteCallState {
    currentCoroutineContext().ensureActive()
    val effectiveCallId = callId ?: ExecutionCallId("call_${UUID.randomUUID()}")
    val isStdio = operation is EnvironmentOperation.McpCallTool || operation is EnvironmentOperation.McpReconnect
    fun offline(message: String) = RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, message)

    // Bind once. A relay consumer always supplies its exact socket and must never route again.
    val owner = if (exactSession == null) {
        boundOwner(environmentId) ?: return if (expectedGeneration == null) {
            offline("Environment '${environmentId.value}' has no active connection.")
        } else {
            expectedGenerationNotDispatched(environmentId, expectedGeneration, currentGeneration = null)
        }
    } else null
    if (expectedGeneration != null) {
        val selectedGeneration = owner?.generation ?: exactSession?.generation
        if (selectedGeneration != expectedGeneration) {
            return expectedGenerationNotDispatched(environmentId, expectedGeneration, selectedGeneration)
        }
    }
    if (owner != null && owner.replicaId != replicaId) {
        if (isStdio && stdioAdmission?.generation != owner.generation) {
            return offline("The remote MCP server is unavailable or its configuration has changed.")
        }
        return relayEnvironmentCommand(environmentId, owner, effectiveCallId, operation, agentId, invocationId, stdioAdmission)
    }

    return when (
        val enqueued = enqueueDispatchCall(
            environmentId = environmentId,
            operation = operation,
            agentId = agentId,
            callId = effectiveCallId,
            invocationId = invocationId,
            exactSession = exactSession,
            expectedGeneration = owner?.generation,
            stdioAdmission = stdioAdmission,
            relayKey = relayKey,
            admitRelay = admitRelay,
        )
    ) {
        is EnqueueDispatchResult.NotDispatched -> enqueued.state
        is EnqueueDispatchResult.Enqueued -> awaitEnqueuedCall(
            dispatch = enqueued.dispatch,
            callerCancelledOnCancel = { it.fromCaller(admitRelay != null) },
        )
    }
}

internal fun LiveAgentSession.canDispatch(exactSession: LiveAgentSession?, expectedGeneration: ConnectionGeneration?): Boolean =
    if (exactSession != null) phase == SessionPhase.Live && this === exactSession
    else !closed && generation == expectedGeneration

internal suspend fun EnvironmentChannel.enqueueDispatchCall(
    environmentId: EnvironmentId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    callId: ExecutionCallId,
    invocationId: String?,
    exactSession: LiveAgentSession?,
    expectedGeneration: ConnectionGeneration? = null,
    stdioAdmission: StdioMcpDispatchAdmission? = null,
    relayKey: String? = null,
    admitRelay: (suspend () -> Boolean)? = null,
    settled: CompletableDeferred<Unit>? = null,
): EnqueueDispatchResult {
    currentCoroutineContext().ensureActive()
    val isStdio = operation is EnvironmentOperation.McpCallTool || operation is EnvironmentOperation.McpReconnect
    val isSpawnTerminal = operation is EnvironmentOperation.SpawnTerminal
    val operationType = operation.diagnosticTypeName()
    fun notDispatched(message: String) = EnqueueDispatchResult.NotDispatched(
        RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, message),
    )

    fun resolveActiveSessionLocked(): Pair<LiveAgentSession?, RemoteCallState.FailedNotDispatched?> {
        val live = liveSessions[environmentId]?.takeIf {
            it.canDispatch(exactSession, expectedGeneration) && it.envOwner.isVisibleTo(currentUser())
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
        if (failed != null) return EnqueueDispatchResult.NotDispatched(failed)
        checkNotNull(live)
        if (relayKey != null) live.admittingRelayKeys.add(relayKey)
        live
    }
    if (relayKey != null) onEnvironmentStateChanged()

    var issuedCliTokenId: String? = null
    var registeredHandle: PendingCallHandle? = null
    var primaryFailure: Throwable? = null

    try {
        val injectedEnv = if (operation is EnvironmentOperation.SpawnTerminal && agentId != null) {
            val injected = injector.inject(environmentId, operation, agentId, invocationId)
            issuedCliTokenId = injected.credentialId
            injected.variables
        } else {
            emptyMap()
        }

        val dispatchFrame = EnvironmentControlFrame.DispatchCall(
            callId = callId,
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
                return notDispatched(diagnostic)
            }
            // Capacity waits and credential issuance can outlive the generation or queue deadline.
            val admitted = boundOwner(environmentId) == initialSession.owner(replicaId) && (admitRelay?.invoke() != false)
            if (!admitted) return notDispatched("Environment '${environmentId.value}' dispatch expired or connection changed.")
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
                check(callId !in live.pendingCalls) {
                    "Call ID '${callId.value}' is already active on '${environmentId.value}'."
                }
                // Order admission, config sync, and DispatchCall enqueue on controlOutgoing
                // atomically under stateLock without ever suspending while holding the lock.
                when (live.outgoing.tryEnqueueControl(dispatchFrame, frameBytes, settled = settled)) {
                    ControlEnqueueResult.Enqueued -> {
                        val handle = PendingCallHandle(
                            ownerSession = live,
                            callId = callId,
                            generation = live.generation,
                            relayKey = relayKey,
                        )
                        if (relayKey != null) live.admittingRelayKeys.remove(relayKey)
                        live.pendingCalls[callId] = handle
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
            if (rejected != null) return EnqueueDispatchResult.NotDispatched(rejected)
        }

        val handle = checkNotNull(registeredHandle)
        onEnvironmentStateChanged()
        logCallLifecycleDebug(dispatcherLogger) {
            "Dispatched environment call: env='${environmentId.safeDiagnosticId()}' " +
                "generation=${handle.generation.value} callId=${callId.safeDiagnosticId()} " +
                "operationType=$operationType"
        }
        return EnqueueDispatchResult.Enqueued(
            EnqueuedDispatch(
                live = initialSession,
                handle = handle,
                operationType = operationType,
                isSpawnTerminal = isSpawnTerminal,
                issuedCliTokenId = issuedCliTokenId,
            ),
        )
    } catch (cancel: CancellationException) {
        primaryFailure = cancel
        val callerCancelled = cancel.fromCaller(admitRelay != null)
        logCallLifecycleDebug(dispatcherLogger) {
            "Consumed environment call cancellation: env='${environmentId.safeDiagnosticId()}' " +
                "generation=${initialSession.generation.value} callId=${callId.safeDiagnosticId()} " +
                "operationType=$operationType callerCancelled=$callerCancelled dispatched=false"
        }
        throw cancel
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (registeredHandle == null) {
            if (relayKey != null) {
                val removed = synchronized(stateLock) { initialSession.admittingRelayKeys.remove(relayKey) }
                if (removed) onEnvironmentStateChanged()
            }
            revokeEphemeralCliCredential(
                environmentId = environmentId,
                generation = initialSession.generation,
                callId = callId,
                credentialId = issuedCliTokenId,
                primaryFailure = primaryFailure,
            )
        }
    }
}

internal fun CancellationException.fromCaller(relayed: Boolean): Boolean = !relayed || this is RelayCallerCancelled

internal fun RemoteCallState.retainsTerminalCredential(): Boolean =
    this is RemoteCallState.Succeeded || this is RemoteCallState.FailedDisconnectedUnknownOutcome

internal fun retainCancelledTerminalCredential(unsent: Boolean, callerCancelled: Boolean): Boolean =
    !unsent && !callerCancelled

internal suspend fun EnvironmentChannel.awaitEnqueuedCall(
    dispatch: EnqueuedDispatch,
    callerCancelledOnCancel: (CancellationException) -> Boolean,
): RemoteCallState {
    val live = dispatch.live
    val handle = dispatch.handle
    var retainCliTokenForTerminal = false
    var cancelled = false
    var primaryFailure: Throwable? = null
    try {
        val terminal = handle.deferred.await()
        logCallLifecycleDebug(dispatcherLogger) {
            "Consumed environment call result: env='${live.environmentId.safeDiagnosticId()}' " +
                "generation=${handle.generation.value} callId=${handle.callId.safeDiagnosticId()} " +
                "operationType=${dispatch.operationType} state=${terminal.diagnosticTypeName()}"
        }
        if (dispatch.isSpawnTerminal && dispatch.issuedCliTokenId != null) {
            // Keep terminal-scoped AgentCli credentials alive across short WS disconnects.
            // They are revoked explicitly on terminal exit, kill, spawn rollback, env revoke, or TTL.
            retainCliTokenForTerminal = terminal.retainsTerminalCredential()
        }
        return terminal
    } catch (cancel: CancellationException) {
        cancelled = true
        primaryFailure = cancel
        cancelEnqueuedCall(dispatch, cancel, callerCancelled = callerCancelledOnCancel(cancel))
        throw cancel
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (!cancelled && !retainCliTokenForTerminal) {
            revokeEphemeralCliCredential(
                environmentId = live.environmentId,
                generation = live.generation,
                callId = handle.callId,
                credentialId = dispatch.issuedCliTokenId,
                primaryFailure = primaryFailure,
            )
        }
    }
}

internal suspend fun EnvironmentChannel.cancelEnqueuedCall(
    dispatch: EnqueuedDispatch,
    cancel: CancellationException,
    callerCancelled: Boolean,
) {
    withContext(NonCancellable) {
        val live = dispatch.live
        val handle = dispatch.handle
        val effectiveCallId = handle.callId
        var retainCliTokenForTerminal = false
        var removedFromPending = false
        var unsent = false
        val shouldSendCancel = synchronized(stateLock) {
            if (live.pendingCalls[effectiveCallId] === handle && !live.closed) {
                live.pendingCalls.remove(effectiveCallId)
                removedFromPending = true
                unsent = live.outgoing.removeUnsentDispatch(effectiveCallId)
                // The socket pump may stop before detachSession classifies in-flight calls.
                retainCliTokenForTerminal = dispatch.isSpawnTerminal && retainCancelledTerminalCredential(unsent, callerCancelled)
                !unsent && callerCancelled
            } else {
                retainCliTokenForTerminal = dispatch.isSpawnTerminal && retainCancelledTerminalCredential(handle.unsentOnDetach, callerCancelled)
                false
            }
        }
        val cancelSent = if (shouldSendCancel) {
            live.outgoing.enqueuePriorityControl(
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
            onEnvironmentStateChanged()
            logCallLifecycleDebug(dispatcherLogger) {
                "Removed pending environment call: env='${live.environmentId.safeDiagnosticId()}' " +
                    "generation=${handle.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                    "reason=${if (callerCancelled) "caller_cancelled" else "relay_cancelled"} " +
                    "unsent=$unsent cancelSent=$cancelSent"
            }
        }
        logCallLifecycleDebug(dispatcherLogger) {
            "Consumed environment call cancellation: env='${live.environmentId.safeDiagnosticId()}' " +
                "generation=${live.generation.value} callId=${effectiveCallId.safeDiagnosticId()} " +
                "operationType=${dispatch.operationType} callerCancelled=$callerCancelled dispatched=true"
        }
        if (!retainCliTokenForTerminal) {
            revokeEphemeralCliCredential(
                environmentId = live.environmentId,
                generation = live.generation,
                callId = effectiveCallId,
                credentialId = dispatch.issuedCliTokenId,
                primaryFailure = cancel,
            )
        }
    }
}

private suspend fun EnvironmentChannel.revokeEphemeralCliCredential(
    environmentId: EnvironmentId,
    generation: ConnectionGeneration,
    callId: ExecutionCallId,
    credentialId: String?,
    primaryFailure: Throwable?,
) {
    if (credentialId == null) return
    revokeWithDeadline(config.deadTimeoutMillis, primaryFailure, { injector.revokeCredential(credentialId) }) { cleanup ->
        dispatcherLogger.warn(diagnostics.forLog(cleanup)) {
            "Failed to revoke CLI credential: env='${environmentId.safeDiagnosticId()}' " +
                "generation=${generation.value} callId=${callId.safeDiagnosticId()} " +
                "credentialId=${credentialId.protectEnvironmentDiagnostic().singleLineDiagnostic()}"
        }
    }
}

internal suspend fun revokeWithDeadline(
    timeoutMillis: Long, primaryFailure: Throwable?, revoke: suspend () -> Unit, report: (Throwable) -> Unit,
) {
    withContext(NonCancellable) {
        try {
            withTimeout(timeoutMillis) { revoke() }
        } catch (cleanup: Throwable) {
            if (primaryFailure == null && cleanup !is Exception) throw cleanup
            if (cleanup !== primaryFailure) primaryFailure?.addSuppressed(cleanup)
            // Callers normally consume cancellation without logging its suppressed failures.
            if (primaryFailure == null || primaryFailure is CancellationException) {
                report(cleanup)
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
