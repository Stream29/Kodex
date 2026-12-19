package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val relayLogger = KotlinLogging.logger {}

internal class RelayCallerCancelled : CancellationException("Cancelled by remote caller")

internal const val MaxActiveRelayCommands = 32

/** Shared across all sockets. Like the WS control lane, an oversized frame can run alone. */
private object RelayBudget {
    private data class Used(val slots: Int = 0, val bytes: Long = 0)
    private val used = MutableStateFlow(Used())
    private val admission = Mutex()

    suspend fun reserve(bytes: Long) = admission.withLock {
        used.first {
            it.slots == 0 || (it.slots < MaxActiveRelayCommands && it.bytes + bytes <= DefaultControlOutgoingMaxBytes)
        }
        used.update { Used(it.slots + 1, it.bytes + bytes) }
    }

    fun release(bytes: Long) = used.update { Used(it.slots - 1, it.bytes - bytes) }
}

// Never serialize DispatchCall or AcpBridgeOpen: both may contain owner-issued credentials.
@Serializable
internal data class EnvironmentCommandRequest(
    val callId: ExecutionCallId,
    val operation: EnvironmentOperation,
    val agentId: AgentId?,
    val invocationId: String?,
    val stdioAdmission: StdioMcpDispatchAdmission?,
)

@Serializable
private data class CallReply(
    val outcome: EnvironmentCallOutcome? = null,
    val disconnect: DisconnectReason? = null,
    val message: String = "",
) {
    fun state(generation: ConnectionGeneration): RemoteCallState = when {
        outcome != null -> outcomeToRemoteCallState(outcome)
        disconnect != null -> RemoteCallState.FailedDisconnectedUnknownOutcome(generation, disconnect, message)
        else -> unavailable(message)
    }
}

private fun RemoteCallState.reply(): CallReply = when (this) {
    is RemoteCallState.Succeeded -> CallReply(EnvironmentCallOutcome.Succeeded(result))
    is RemoteCallState.FailedToolError -> CallReply(EnvironmentCallOutcome.ToolError(message, code))
    is RemoteCallState.CancelledByBackend -> CallReply(EnvironmentCallOutcome.Cancelled(reason))
    is RemoteCallState.FailedNotDispatched -> CallReply(message = message)
    is RemoteCallState.FailedDisconnectedUnknownOutcome -> CallReply(disconnect = reason, message = message)
}

private fun unavailable(message: String) =
    RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, message)

public fun interface EnvironmentCommandStore {
    public fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute
}

/** A single-use claim per attempt. Enqueue, admission and reply must fence on the exact lease. */
public interface CommandRoute {
    public val stream: String
    public suspend fun enqueue(key: String, kind: String, payload: String): Boolean
    public suspend fun missing(keys: Array<String>): List<String>
    public suspend fun peek(): List<String>?
    public suspend fun reply(key: String): String?
    public suspend fun release(key: String)
    public suspend fun claim(key: String, entryId: String): String?
    public suspend fun admit(key: String): Boolean
    public suspend fun finish(key: String, reply: String)
}

private val EnvironmentChannel.recheck: Long get() = minOf(1_000L, (config.deadTimeoutMillis / 3).coerceAtLeast(1L))

public suspend fun EnvironmentChannel.forwardAcpOpen(liveOwner: EnvironmentOwner, request: AcpOpenRequest) {
    val route = commands.route(request.environmentId, liveOwner, config.deadTimeoutMillis)
    check(route.enqueue("${route.stream}:acp:${request.bridgeId}", "open", Json.encodeToString(request))) {
        "The environment connection changed or the ACP open request expired."
    }
}

internal suspend fun EnvironmentChannel.relayEnvironmentCommand(
    environmentId: EnvironmentId,
    owner: EnvironmentOwner,
    callId: ExecutionCallId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    invocationId: String?,
    stdioAdmission: StdioMcpDispatchAdmission?,
): RemoteCallState {
    val route = commands.route(environmentId, owner, config.deadTimeoutMillis)
    val key = "${route.stream}:reply:${UUID.randomUUID()}"
    val payload = Json.encodeToString(EnvironmentCommandRequest(callId, operation, agentId, invocationId, stdioAdmission))
    fun unknown() = RemoteCallState.FailedDisconnectedUnknownOutcome(
        owner.generation, DisconnectReason.SocketClosed, "Lost the remote dispatch receipt; the action may have executed.",
    )
    return owners.withSubscription(key, capacity = 1) { wakeups ->
        try {
            if (!route.enqueue(key, "call", payload)) {
                return@withSubscription unavailable("Environment connection changed before dispatch.")
            }
            while (true) {
                when (val status = route.reply(key)) {
                    "pending" -> withTimeoutOrNull(recheck) { wakeups.receive() }
                    "offline" -> return@withSubscription unavailable("Environment disconnected before dispatch.")
                    null -> return@withSubscription unknown()
                    else -> return@withSubscription Json.decodeFromString<CallReply>(status).state(owner.generation)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            unknown()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            relayLogger.warn(diagnostics.forLog(failure)) { "Remote dispatch receipt failed for $environmentId." }
            unknown()
        } finally {
            // An interrupted XADD is ambiguous too. Invalidate the attempt even if its receipt was lost.
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(recheck) { route.release(key) }
                } catch (failure: Exception) {
                    relayLogger.warn(diagnostics.forLog(failure)) { "Remote dispatch cleanup deferred to expiry." }
                }
            }
        }
    }
}

internal suspend fun EnvironmentChannel.runEnvironmentCommands(live: LiveAgentSession): Unit = coroutineScope {
    val owner = EnvironmentOwner(live.generation, replicaId, live.kodexHome)
    val route = commands.route(live.environmentId, owner, config.deadTimeoutMillis)
    val active = ConcurrentHashMap<String, Job>()
    // Cancellation must not wait for a permit, a payload read or the tail of the command stream.
    owners.withSubscription("${route.stream}:cancel", capacity = 1) { cancellations ->
        val monitor = launch {
            while (!live.closed) {
                val keys = active.keys.toTypedArray()
                if (keys.isNotEmpty()) {
                    val lost = route.missing(keys)
                    lost.forEach { active[it]?.cancel(RelayCallerCancelled()) }
                }
                withTimeoutOrNull(recheck) { cancellations.receive() }
            }
        }
        try {
            owners.withSubscription(route.stream, capacity = 1) { wakeups ->
                while (!live.closed) {
                    currentCoroutineContext().ensureActive()
                    // Inspect only the head metadata. Waiting sockets retain no serialized payload.
                    val head = route.peek()
                    if (head.isNullOrEmpty()) {
                        if (owners.current(live.environmentId) != owner) break
                        withTimeoutOrNull(config.heartbeatIntervalMillis) { wakeups.receive() }
                        continue
                    }
                    val (entryId, key, kind, length) = head
                    val bytes = length.toLong()
                    RelayBudget.reserve(bytes)
                    var transferred = false
                    try {
                        val payload = route.claim(key, entryId)
                        if (payload == null) {
                            if (owners.current(live.environmentId) != owner) break
                            continue
                        }
                        val job = launch(start = CoroutineStart.LAZY) {
                            executeRelayedCommand(live, route, key, kind, payload)
                        }
                        if (kind == "call") active[key] = job
                        job.invokeOnCompletion {
                            active.remove(key, job)
                            RelayBudget.release(bytes)
                        }
                        transferred = true
                        job.start()
                    } finally {
                        if (!transferred) RelayBudget.release(bytes)
                    }
                }
            }
        } finally {
            monitor.cancel()
            active.values.forEach { it.cancel() }
        }
    }
}

private suspend fun EnvironmentChannel.executeRelayedCommand(
    live: LiveAgentSession, route: CommandRoute, key: String, kind: String, payload: String,
) {
    try {
        if (kind == "open") {
            val request = Json.decodeFromString<AcpOpenRequest>(payload)
            if (request.environmentId == live.environmentId && route.admit(key)) {
                openAcp(live, request)
            }
            return
        }
        val request = Json.decodeFromString<EnvironmentCommandRequest>(payload)
        val state = executeDispatchCall(
            live.environmentId, request.operation, request.agentId, request.callId,
            request.invocationId, live, request.stdioAdmission,
            admitRelay = { route.admit(key) },
        ).state
        route.finish(key, Json.encodeToString(state.reply()))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        relayLogger.warn(diagnostics.forLog(failure)) { "Environment command failed for ${live.environmentId}." }
        if (kind == "call") {
            val reply = CallReply(disconnect = DisconnectReason.SocketClosed, message = "Dispatch failed.")
            route.finish(key, Json.encodeToString(reply))
        }
    }
}


@Serializable
public data class AcpOpenRequest(
    public val environmentId: EnvironmentId,
    public val bridgeId: String,
    public val workerReplicaId: String,
    public val agentId: Int?,
    public val invocationId: String?,
    public val command: String,
    public val args: List<String>,
    public val backendUrl: String,
)
