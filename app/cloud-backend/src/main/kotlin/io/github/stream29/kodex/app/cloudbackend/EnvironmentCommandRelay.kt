package io.github.stream29.kodex.app.cloudbackend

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
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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

private fun EnvironmentConnectionHub.commandStream(id: EnvironmentId, owner: EnvironmentOwner) =
    "${namespace.trimEnd(':')}:env:cmd:${id.value}:${owner.generation.value}"

/**
 * One request key per attempt. Its initial Redis TTL is the dispatch deadline (also for a late
 * EVAL after reconnect). Only a running call may be extended by its caller. The original stream
 * entry ID is its single-use claim; a copied entry or a repeated wakeup cannot execute it again.
 */
private class CommandRoute(
    val hub: EnvironmentConnectionHub,
    val id: EnvironmentId,
    val owner: EnvironmentOwner,
) {
    val stream = hub.commandStream(id, owner)
    val ttl = hub.config.deadTimeoutMillis
    val recheck = minOf(1_000L, (ttl / 3).coerceAtLeast(1L))
    private val encodedOwner = Json.encodeToString(owner)

    suspend fun run(script: RedisLuaScript, key: String, vararg args: String): String? =
        hub.redis.connectStrings().evalLuaScript<String, String, String>(
            script, ScriptOutputType.VALUE, arrayOf(hub.owners.key(id), stream, key),
            arrayOf(encodedOwner, ttl.toString(), *args),
        )

    suspend fun enqueue(key: String, kind: String, payload: String): Boolean {
        val connection = hub.redis.connectStrings()
        check(connection.async().set(key, "new", SetArgs.Builder.nx().px(ttl)).awaitRedisCancellable() == "OK")
        return run(submitCommand, key, kind, payload) != null
    }
}

internal suspend fun EnvironmentConnectionHub.forwardAcpOpen(liveOwner: EnvironmentOwner, request: AcpOpenRequest) {
    val route = CommandRoute(this, request.environmentId, liveOwner)
    check(route.enqueue("${route.stream}:acp:${request.bridgeId}", "open", Json.encodeToString(request))) {
        "The environment connection changed or the ACP open request expired."
    }
}

internal suspend fun EnvironmentConnectionHub.relayEnvironmentCommand(
    environmentId: EnvironmentId,
    owner: EnvironmentOwner,
    callId: ExecutionCallId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    invocationId: String?,
    stdioAdmission: StdioMcpDispatchAdmission?,
): RemoteCallState {
    val route = CommandRoute(this, environmentId, owner)
    val key = "${route.stream}:reply:${UUID.randomUUID()}"
    val payload = Json.encodeToString(EnvironmentCommandRequest(callId, operation, agentId, invocationId, stdioAdmission))
    fun unknown() = RemoteCallState.FailedDisconnectedUnknownOutcome(
        owner.generation, DisconnectReason.SocketClosed, "Lost the remote dispatch receipt; the action may have executed.",
    )
    return bus.withSubscription(key, capacity = 1) { wakeups ->
        try {
            if (!route.enqueue(key, "call", payload)) {
                return@withSubscription unavailable("Environment connection changed before dispatch.")
            }
            while (true) {
                when (val status = route.run(readReply, key)) {
                    "pending" -> withTimeoutOrNull(route.recheck) { wakeups.receive() }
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
            relayLogger.warn(failure.forDiagnosticLog()) { "Remote dispatch receipt failed for $environmentId." }
            unknown()
        } finally {
            // An interrupted XADD is ambiguous too. Invalidate the attempt even if its receipt was lost.
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(route.recheck) { route.run(releaseCall, key) }
                } catch (failure: Exception) {
                    relayLogger.warn(failure.forDiagnosticLog()) { "Remote dispatch cleanup deferred to expiry." }
                }
            }
        }
    }
}

internal suspend fun EnvironmentConnectionHub.runEnvironmentCommands(live: LiveAgentSession): Unit = coroutineScope {
    val owner = EnvironmentOwner(live.generation, replicaId, live.kodexHome)
    val route = CommandRoute(this@runEnvironmentCommands, live.environmentId, owner)
    val active = ConcurrentHashMap<String, Job>()
    val connection = redis.connectStrings()
    // Cancellation must not wait for a permit, a payload read or the tail of the command stream.
    bus.withSubscription("${route.stream}:cancel", capacity = 1) { cancellations ->
        val monitor = launch {
            while (!live.closed) {
                val keys = active.keys.toTypedArray()
                if (keys.isNotEmpty()) {
                    val lost = connection.evalLuaScript<String, String, List<String>>(
                        missingRequests, ScriptOutputType.MULTI, keys, emptyArray(),
                    )
                    lost.orEmpty().forEach { active[it]?.cancel(RelayCallerCancelled()) }
                }
                withTimeoutOrNull(route.recheck) { cancellations.receive() }
            }
        }
        try {
            bus.withSubscription(route.stream, capacity = 1) { wakeups ->
                while (!live.closed) {
                    currentCoroutineContext().ensureActive()
                    // Inspect only the head metadata. Waiting sockets retain no serialized payload.
                    val head = connection.evalLuaScript<String, String, List<String>>(
                        peekCommand, ScriptOutputType.MULTI, arrayOf(route.stream), emptyArray(),
                    )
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
                        val payload = route.run(claimCommand, key, entryId)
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

private suspend fun EnvironmentConnectionHub.executeRelayedCommand(
    live: LiveAgentSession, route: CommandRoute, key: String, kind: String, payload: String,
) {
    try {
        if (kind == "open") {
            val request = Json.decodeFromString<AcpOpenRequest>(payload)
            if (request.environmentId == live.environmentId && route.run(admitCommand, key) != null) {
                acp.openLocal(live, request)
            }
            return
        }
        val request = Json.decodeFromString<EnvironmentCommandRequest>(payload)
        val state = executeDispatchCall(
            live.environmentId, request.operation, request.agentId, request.callId,
            request.invocationId, live, request.stdioAdmission,
            admitRelay = { route.run(admitCommand, key) != null },
        ).state
        route.run(finishCall, key, Json.encodeToString(state.reply()))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        relayLogger.warn(failure.forDiagnosticLog()) { "Environment command failed for ${live.environmentId}." }
        if (kind == "call") {
            val reply = CallReply(disconnect = DisconnectReason.SocketClosed, message = "Dispatch failed.")
            route.run(finishCall, key, Json.encodeToString(reply))
        }
    }
}

private val missingRequests = RedisLuaScript(
    """
    local missing = {}
    for _, key in ipairs(KEYS) do
        if redis.call('EXISTS', key) == 0 then table.insert(missing, key) end
    end
    return missing
    """.trimIndent(),
)

private val peekCommand = RedisLuaScript(
    """
    local entry = redis.call('XRANGE', KEYS[1], '-', '+', 'COUNT', 1)[1]
    if not entry then return {} end
    local fields = {}
    for i = 1, #entry[2], 2 do fields[entry[2][i]] = entry[2][i+1] end
    return {entry[1], fields.key, fields.kind, tostring(#fields.payload)}
    """.trimIndent(),
)

// KEYS: exact owner lease, generation-specific stream, request key. ARGV starts with owner and TTL.
private val submitCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('GET', KEYS[3]) ~= 'new' then return nil end
    local id = redis.call('XADD', KEYS[2], '*', 'key', KEYS[3], 'kind', ARGV[3], 'payload', ARGV[4])
    redis.call('SET', KEYS[3], id, 'KEEPTTL')
    redis.call('PEXPIRE', KEYS[2], ARGV[2])
    redis.call('PUBLISH', KEYS[2], '1')
    return id
    """.trimIndent(),
)

private val claimCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
    local entry = redis.call('XRANGE', KEYS[2], ARGV[3], ARGV[3])[1]
    if not entry then return nil end
    redis.call('XDEL', KEYS[2], ARGV[3])
    if redis.call('GET', KEYS[3]) ~= ARGV[3] then return nil end
    redis.call('SET', KEYS[3], 'claimed', 'KEEPTTL')
    for i = 1, #entry[2], 2 do
        if entry[2][i] == 'payload' then return entry[2][i+1] end
    end
    return nil
    """.trimIndent(),
)

private val admitCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
    local state = redis.call('GET', KEYS[3])
    if state ~= 'claimed' and state ~= 'running' then return nil end
    return redis.call('SET', KEYS[3], 'running', 'PX', ARGV[2])
    """.trimIndent(),
)

private val readReply = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    if not state or string.sub(state, 1, 1) == '{' then return state end
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then
        if state == 'running' then return nil end
        return 'offline'
    end
    if state == 'running' then redis.call('PEXPIRE', KEYS[3], ARGV[2]) end
    return 'pending'
    """.trimIndent(),
)

private val finishCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    if state ~= 'claimed' and state ~= 'running' then return nil end
    redis.call('SET', KEYS[3], ARGV[3], 'PX', ARGV[2])
    redis.call('PUBLISH', KEYS[3], '1')
    return 'ok'
    """.trimIndent(),
)

private val releaseCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    redis.call('DEL', KEYS[3])
    if not state or state == 'new' or string.sub(state, 1, 1) == '{' then return nil end
    if state ~= 'claimed' and state ~= 'running' then
        redis.call('XDEL', KEYS[2], state)
    elseif redis.call('GET', KEYS[1]) == ARGV[1] then
        redis.call('PUBLISH', KEYS[2] .. ':cancel', '1')
    end
    return 'ok'
    """.trimIndent(),
)
