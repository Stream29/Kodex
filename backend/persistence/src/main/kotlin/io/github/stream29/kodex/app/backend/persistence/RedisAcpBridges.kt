package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.RemoteAcpBridgeTransport
import io.github.stream29.kodex.acp.backend.RemoteAcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.AcpOpenRequest
import io.github.stream29.kodex.environment.host.EnvironmentAcpTransport
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.LiveAgentSession
import io.github.stream29.kodex.environment.host.forwardAcpOpen
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable
import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.util.UUID
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger {}
private val BridgeLease = 30.seconds
private val OpenTimeout = 10.seconds

/** Only launch coordinates cross the command stream. The WS replica issues its own credential. */
@Serializable
private data class BridgeOwner(
    val bridgeId: String,
    val workerReplicaId: String,
    val invocationId: String?,
    val envId: EnvironmentId,
    val gen: Long,
)

/** One directory record per bound process. Unbound probes use a bridge-specific key. */
public class RedisAcpBridges(
    private val channel: () -> EnvironmentChannel,
    private val owners: RedisEnvironmentOwnerDirectory,
    private val agentCliRegistry: AgentCliCredentialRegistry,
    private val scope: CoroutineScope,
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    namespace: String,
    private val replicaId: String,
) : RemoteAcpBridgeTransport {
    private val prefix = "${namespace.trimEnd(':')}:acp"
    private val streams = RedisBoundedByteStream(redis, bus, namespace, replicaId)
    private val creditWindowChunks: Int = AcpStreamCreditWindowChunks.also { window ->
        check(window == RedisBoundedByteStream.MaxChunks) {
            "ACP credit window ($window) must match RedisBoundedByteStream.MaxChunks (${RedisBoundedByteStream.MaxChunks})."
        }
    }

    private inner class Route(request: AcpOpenRequest, val environment: EnvironmentOwner) {
        val id = request.bridgeId
        val env = request.environmentId
        val gen = environment.generation.value
        val key = if (request.agentId != null && request.invocationId != null) {
            "$prefix:owner:${request.agentId}"
        } else "$prefix:probe:$id"
        val owner = Json.encodeToString(BridgeOwner(id, request.workerReplicaId, request.invocationId, env, gen))
        val changes = "$key:changes"
        fun streamId(direction: String) = "acp:$id:$direction"

        suspend fun update(op: String, value: String = ""): String = command(
            key, env, op, owner, Json.encodeToString(environment), value,
        )

        suspend fun create(direction: String) = streams.create(
            streamId(direction), env.value, direction, gen, creatorWrites = direction == "c2d", ttl = BridgeLease,
        )

        suspend fun acquire() {
            val result = update("create")
            if (result == "opening") return
            if (result == "busy") {
                // A local close() is non-suspending; the old process may still be flushing
                // its tail barrier. Only retry after observing actual retirement in Redis.
                val acquired = withTimeoutOrNull(1.seconds) {
                    bus.withSubscription(changes, capacity = 1) { signals ->
                        var state = update("create")
                        while (state == "busy") {
                            withTimeoutOrNull(250L) { signals.receive() }
                            state = update("create")
                        }
                        state == "opening"
                    }
                }
                if (acquired == true) return
                throw AcpEnvironmentOfflineException(env.value, "Another worker still owns the ACP bridge.")
            }
            throw AcpEnvironmentOfflineException(env.value)
        }

        suspend fun claim(direction: String): RedisBoundedByteStream.Endpoint {
            val claim = streams.claim(streamId(direction), env.value, direction, gen)
            return (claim as? RedisBoundedByteStream.Claim.Accepted)?.endpoint
                ?: error("ACP $direction stream is no longer available.")
        }

        suspend fun retire(cause: AcpBridgeCloseCause) {
            update("close", cause.diagnostic(id))
        }
    }

    override suspend fun open(
        id: EnvironmentId, command: String, args: List<String>, agent: AgentId?, invocationId: String?, url: String,
    ): Pair<Long, RemoteAcpTransport> {
        val environment = owners.current(id) ?: throw AcpEnvironmentOfflineException(id.value)
        val request = AcpOpenRequest(id, UUID.randomUUID().toString(), replicaId, agent?.value, invocationId, command, args, url)
        val route = Route(request, environment)
        val c2d = route.create("c2d")
        val d2c = try {
            route.create("d2c")
        } catch (failure: Throwable) {
            runCatching { c2d.cancel() }.onFailure(failure::addSuppressed)
            throw failure
        }
        val transport = RemoteAcpTransport(route.id, c2d::send, d2c::consume, d2c::complete)
        val ready = CompletableDeferred<Unit>()
        val worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                currentCoroutineContext().ensureActive()
                route.acquire()
                channel().forwardAcpOpen(environment, request)
                bus.withSubscription(route.changes, capacity = 1) { signals ->
                    while (!transport.closed.isCompleted) {
                        when (val state = route.update("renew")) {
                            "opening" -> Unit
                            "ready" -> ready.complete(Unit)
                            else -> {
                                val reason = state.ifEmpty { AcpBridgeCloseCause.LostOwner.diagnostic(route.id) }
                                transport.disconnect(reason)
                                ready.completeExceptionally(IllegalStateException(reason))
                                break
                            }
                        }
                        c2d.renew(BridgeLease)
                        d2c.renew(BridgeLease)
                        withTimeoutOrNull(if (ready.isCompleted) BridgeLease / 3 else 1.seconds) {
                            select<Unit> {
                                signals.onReceive { }
                                transport.closed.onAwait { }
                            }
                        }
                    }
                }
                val cause = transport.closed.await()
                if (cause != null && !cause.urgentClose && ready.isCompleted) {
                    // Preserve the WS close barrier: finish after the last send, then wait until
                    // the socket's bounded outgoing lane has accepted the entire prefix.
                    withTimeoutOrNull(OpenTimeout) {
                        c2d.finish(if (cause === AcpBridgeCloseCause.ConsumerStopped) "consumer-stopped" else "")
                        c2d.awaitCompletion()
                    }
                }
            } catch (failure: Throwable) {
                ready.completeExceptionally(failure)
                if (currentCoroutineContext().isActive) logger.warn { "ACP worker bridge ${route.id} lost its transport." }
            } finally {
                val lost = AcpBridgeCloseCause.LostOwner
                transport.disconnect(lost.diagnostic(route.id))
                ready.completeExceptionally(IllegalStateException(lost.diagnostic(route.id)))
                withContext(NonCancellable) {
                    val cause = transport.closed.await() ?: lost
                    cleanup(route.id) { route.retire(cause) }
                    cleanup(route.id) { c2d.cancel() }
                    cleanup(route.id) { d2c.cancel() }
                }
            }
        }
        try {
            check(withTimeoutOrNull(OpenTimeout) { ready.await() } != null) { "The environment did not open its ACP bridge." }
            check(transport.isOpen) { "ACP bridge disconnected during startup." }
            return route.gen to transport
        } catch (failure: Throwable) {
            worker.cancel()
            throw failure
        }
    }

    /** Called by the environment command pump. Never hold up sibling commands while waiting for Ready. */
    public fun openLocal(live: LiveAgentSession, request: AcpOpenRequest) {
        if (live.environmentId != request.environmentId) return
        val route = Route(request, live.owner(replicaId))
        scope.launch {
            var attached: EnvironmentAcpTransport? = null
            var credentialId: String? = null
            var claimed = false
            try {
                if (route.update("check") != "opening") return@launch
                val c2d = route.claim("c2d")
                claimed = true
                val d2c = route.claim("d2c")
                val bridge = channel().attachAcpBridge(live, route.id, creditWindowChunks)
                attached = bridge
                val environment = request.agentId?.let { id ->
                    val credential = request.invocationId?.let { invocation ->
                        check(route.update("check") == "opening" && bridge.isOpen)
                        agentCliRegistry.issue(
                            AgentCliHostKey(AgentId(id), invocation, live.environmentId, live.generation),
                            ttl = 12.hours,
                        ).also { credentialId = it.credentialId }
                    }
                    mapOf(
                        "KODEX_AGENT_ID" to id.toString(),
                        KodexInvocationIdEnvironmentVariable to request.invocationId.orEmpty(),
                        "KODEX_BACKEND_URL" to request.backendUrl,
                        "KODEX_BACKEND_TOKEN" to credential?.plaintextToken.orEmpty(),
                    )
                }.orEmpty()
                check(route.update("check") == "opening" && bridge.isOpen)
                withTimeout(OpenTimeout) {
                    check(channel().sendAcpOpen(live,
                        EnvironmentControlFrame.AcpBridgeOpen(live.generation, route.id, request.command, request.args, environment),
                    ))
                    bridge.awaitReady()
                }
                check(route.update("ready") == "ready" && (bridge.isOpen || bridge.cleanExit))
                coroutineScope {
                    val inbound = launch { bridge.relayFromDaemon(d2c::send) }
                    val ackObserver = launch { d2c.observeAcked(bridge::notifyAcked) }
                    val outbound = launch {
                        val receipt = c2d.consume(bridge::relayToDaemon)
                        val cause = if (receipt == "consumer-stopped") {
                            AcpBridgeCloseCause.ConsumerStopped
                        } else AcpBridgeCloseCause.LocalClose
                        bridge.end(cause)
                        c2d.complete("")
                    }
                    bus.withSubscription(route.changes, capacity = 1) { signals ->
                        while (bridge.isOpen) {
                            val state = route.update("check")
                            if (state != "ready") {
                                bridge.end(remoteCloseCause(route.id, state))
                                break
                            }
                            withTimeoutOrNull(BridgeLease / 3) {
                                select<Unit> {
                                    signals.onReceive { }
                                    bridge.closed.onAwait { }
                                }
                            }
                        }
                    }
                    val cause = bridge.closed.await()
                    ackObserver.cancel()
                    if (cause.urgentClose || !cause.notifyDaemon) outbound.cancel()
                    if (bridge.cleanExit) {
                        // Drain the WS handoff before EOF. The reader returns credit per chunk
                        // and confirms EOF only after delivering the final complete RPC.
                        withTimeout(BridgeLease) {
                            inbound.join()
                            d2c.finish()
                            d2c.awaitCompletion()
                        }
                    } else {
                        inbound.cancel()
                    }
                }
            } catch (failure: Throwable) {
                val bridge = attached
                if (currentCoroutineContext().isActive && bridge?.isOpen == true) {
                    // Stream cancellation can beat the directory wakeup. Read the fenced reason
                    // before reporting a generic disconnect, even in that ordering.
                    val state = runCatching { route.update("check") }.getOrNull()
                    bridge.end(remoteCloseCause(route.id, state))
                }
            } finally {
                if (claimed) {
                    attached?.end(AcpBridgeCloseCause.LostOwner)
                    withContext(NonCancellable) {
                        cleanup(route.id) { route.retire(attached?.closed?.await() ?: AcpBridgeCloseCause.LostOwner) }
                        credentialId?.let { issued -> cleanup(route.id) { agentCliRegistry.revokeByCredentialId(issued) } }
                    }
                }
            }
        }
    }

    private fun remoteCloseCause(id: String, state: String?) =
        if (state == AcpBridgeCloseCause.OversizedLine.diagnostic(id)) AcpBridgeCloseCause.OversizedLine
        else AcpBridgeCloseCause.LostOwner

    private suspend fun cleanup(id: String, action: suspend () -> Unit) {
        try {
            withTimeout(OpenTimeout) { action() }
        } catch (failure: Exception) {
            logger.warn { "Could not clean up ACP bridge $id: ${failure::class.simpleName}" }
        }
    }

    private suspend fun lookup(
        agentId: AgentId, invocationId: String, envId: String, generation: Long, attachment: Long? = null,
    ): String? {
        val key = "$prefix:owner:${agentId.value}"
        val env = EnvironmentId(envId)
        val environment = owners.current(env)?.takeIf { it.generation.value == generation } ?: return null
        val raw = redis.connectStrings().async().hget(key, "owner").awaitRedisCancellable() ?: return null
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        if (owner.envId != env || owner.gen != generation || owner.invocationId != invocationId) return null
        val op = if (attachment == null) "lookup" else "attach"
        return command(key, env, op, raw, Json.encodeToString(environment), attachment?.toString().orEmpty())
            .takeIf { it.isNotEmpty() }
    }

    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        lookup(agentId, invocationId, envId, generation) != null

    override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = lookup(agentId, invocationId, envId, generation)?.toLongOrNull()?.let {
        LiveAcpAttachment(agentId, invocationId, envId, generation, it)
    }

    override suspend fun publishAttachment(attachment: LiveAcpAttachment) {
        with(attachment) {
            check(lookup(agentId, invocationId, environmentId, connectionGeneration, attachmentGeneration) != null) {
                "ACP bridge disconnected while attaching."
            }
        }
    }

    override suspend fun closeAgent(agentId: AgentId) {
        val key = "$prefix:owner:${agentId.value}"
        val raw = redis.connectStrings().async().hget(key, "owner").awaitRedisCancellable() ?: return
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        command(key, owner.envId, "close", raw, "", AcpBridgeCloseCause.LostOwner.diagnostic(owner.bridgeId))
    }

    private suspend fun command(
        key: String, env: EnvironmentId, op: String, owner: String, environment: String, value: String,
    ): String = redis.connectStrings().evalLuaScript<String, String, String>(
        bridgeCommand, ScriptOutputType.VALUE, arrayOf(key, owners.key(env)),
        arrayOf(op, owner, environment, value, BridgeLease.inWholeMilliseconds.toString()),
    ) ?: error("Missing ACP directory response.")
}

// Compare serialized identities, not Lua numbers: both PG generations and attachment epochs are Long.
private val bridgeCommand = RedisLuaScript(
    """
    local k, env = KEYS[1], KEYS[2]
    local op, owner, expected, value, ttl = unpack(ARGV)
    local function signal() redis.call('PUBLISH', k .. ':changes', '1') end
    if op == 'create' then
        if redis.call('GET', env) ~= expected then return '' end
        if redis.call('EXISTS', k) == 1 and not redis.call('HGET', k, 'closed') then
            -- Only the authoritative replacement generation for this same environment
            -- can fence a live record. A delayed launch is not proof of ownership.
            if redis.call('HGET', k, 'env') ~= env or redis.call('HGET', k, 'lease') == expected then
                return 'busy'
            end
        end
        redis.call('HDEL', k, 'closed', 'attachment')
        redis.call('HSET', k, 'owner', owner, 'state', 'opening', 'env', env, 'lease', expected)
        redis.call('PEXPIRE', k, ttl)
        signal()
        return 'opening'
    end
    if redis.call('HGET', k, 'owner') ~= owner then return '' end
    local closed = redis.call('HGET', k, 'closed')
    if closed then
        if op == 'check' or op == 'renew' then return closed end
        return ''
    end
    if op == 'close' then
        redis.call('HSET', k, 'closed', value)
        redis.call('PEXPIRE', k, ttl)
        signal()
        return ''
    end
    if redis.call('GET', env) ~= expected then return '' end
    local state = redis.call('HGET', k, 'state')
    if op == 'ready' then
        redis.call('HSET', k, 'state', 'ready')
        signal()
        return 'ready'
    end
    if op == 'renew' then redis.call('PEXPIRE', k, ttl) end
    if op == 'lookup' or op == 'attach' then
        if state ~= 'ready' then return '' end
        if op == 'attach' then redis.call('HSET', k, 'attachment', value) end
        return redis.call('HGET', k, 'attachment') or 'process'
    end
    return state
    """.trimIndent(),
)
