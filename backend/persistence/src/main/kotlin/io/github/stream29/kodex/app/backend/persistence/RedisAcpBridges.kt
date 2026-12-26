package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.AcpConfigProjection
import io.github.stream29.kodex.acp.backend.AcpProcessRetirement
import io.github.stream29.kodex.acp.backend.AcpProjectionWrite
import io.github.stream29.kodex.acp.backend.RemoteAcpBridgeTransport
import io.github.stream29.kodex.acp.backend.RemoteAcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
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
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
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
private const val SlowAcpOpenThresholdMs: Long = 3_000L
private val AcpOpenAttemptSequence = AtomicLong(0L)

private fun anonymousAcpBridgeToken(bridgeId: String): String {
    if (bridgeId.isEmpty()) return "none"
    val digest = MessageDigest.getInstance("SHA-256").digest(bridgeId.toByteArray(Charsets.UTF_8))
    val chars = CharArray(12)
    val hex = "0123456789abcdef"
    for (i in 0 until 6) {
        val b = digest[i].toInt() and 0xff
        chars[i * 2] = hex[b ushr 4]
        chars[i * 2 + 1] = hex[b and 0x0f]
    }
    return String(chars)
}

private class AcpOpenDiag(
    val attemptToken: String,
    val bridgeToken: String,
    val role: String,
    val forward: String,
) {
    val startedAt = TimeSource.Monotonic.markNow()
    @Volatile var generationRelation: String = "unknown"
    @Volatile var ownerResult: String = "unknown"
    @Volatile var retirePollCount: Int = 0
    @Volatile var lastCompletedStage: String = "init"
    @Volatile var readyWriteAccepted: String = "unknown"
    @Volatile var workerObservedReady: Boolean = false

    fun emitIfNeeded(outcome: String) {
        val elapsedMs = startedAt.elapsedNow().inWholeMilliseconds
        if (outcome == "ok" && elapsedMs < SlowAcpOpenThresholdMs) return
        val msg = "acp_bridge_open attemptToken=$attemptToken bridgeToken=$bridgeToken role=$role " +
            "generationRelation=$generationRelation ownerResult=$ownerResult " +
            "retirePollCount=$retirePollCount forward=$forward " +
            "lastCompletedStage=$lastCompletedStage elapsedMs=$elapsedMs " +
            "readyWriteAccepted=$readyWriteAccepted workerObservedReady=$workerObservedReady " +
            "outcome=$outcome"
        if (outcome == "ok") logger.info { msg } else logger.warn { msg }
    }
}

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
    turnKeyPrefix: String = "kodex:turn",
) : RemoteAcpBridgeTransport {
    private val prefix = "${namespace.trimEnd(':')}:acp"
    @Volatile private var turns = turnKeyPrefix.trimEnd(':')
    private val listening = java.util.concurrent.atomic.AtomicBoolean()

    /** Install before accepting sockets. Repeated close queries also recover a lost Pub/Sub wakeup. */
    public fun bind(turnKeyPrefix: String) {
        require(turnKeyPrefix.trimEnd(':').isNotBlank())
        turns = turnKeyPrefix.trimEnd(':')
        if (!listening.compareAndSet(false, true)) return
        channel().onAcpTerminated = { env, generation, bridgeId ->
            scope.launch { cleanup(bridgeId) { settleTermination(env, generation, bridgeId) } }
        }
        scope.launch {
            while (isActive) {
                try {
                    bus.withSubscription("$prefix:retire:$replicaId", capacity = 128) { signals ->
                        for (signal in signals) {
                            if (signal !is RedisPubSubEvent.Message) continue
                            val agent = signal.payload.toIntOrNull() ?: continue
                            requestTermination(AgentId(agent))
                        }
                    }
                    break
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    logger.warn { "Retrying ACP retirement subscription: ${failure::class.simpleName}" }
                    delay(500L)
                }
            }
        }
    }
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
        val agent = request.agentId?.let(::AgentId)
        val key = agent?.let(::ownerKey) ?: "$prefix:probe:$id"
        val owner = Json.encodeToString(BridgeOwner(id, request.workerReplicaId, request.invocationId, env, gen))
        val changes = "$key:changes"
        fun streamId(direction: String) = "acp:${environment.envOwner.environmentPartition()}:$id:$direction"

        suspend fun update(op: String, value: String = ""): String = command(
            key, env, op, owner, Json.encodeToString(environment), value, agent,
        )

        suspend fun create(direction: String) = streams.create(
            streamId(direction), env.value, direction, gen, creatorWrites = direction == "c2d", ttl = BridgeLease,
        )

        suspend fun acquire(lease: TurnLeaseId?, diag: AcpOpenDiag? = null) {
            val previous = agent?.let { rawOwner(it) }.orEmpty()
            if (diag != null) {
                if (previous.isEmpty()) {
                    diag.generationRelation = "none"
                } else {
                    val prevGen = runCatching { Json.decodeFromString<BridgeOwner>(previous).gen }.getOrNull()
                    diag.generationRelation = when {
                        prevGen == null -> "unknown"
                        prevGen == gen -> "same"
                        gen > prevGen -> "advanced"
                        else -> "unknown"
                    }
                }
            }
            bus.withSubscription(changes, capacity = 1) { signals ->
                while (true) {
                    val result = command(key, env, "create", owner, Json.encodeToString(environment),
                        lease?.value.orEmpty(), agent, expected = previous)
                    when (result) {
                        "opening" -> {
                            diag?.ownerResult = "opening"
                            break
                        }
                        "retiring" -> {
                            diag?.ownerResult = "retiring"
                            if (diag != null) diag.retirePollCount += 1
                            signalTermination(checkNotNull(agent), Json.decodeFromString(previous))
                            withTimeoutOrNull(500L) { signals.receive() }
                        }
                        else -> {
                            diag?.ownerResult = "rejected"
                            throw AcpEnvironmentOfflineException(env.value, "ACP launch authority changed.")
                        }
                    }
                }
            }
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
        turnLease: TurnLeaseId?,
    ): Pair<Long, RemoteAcpTransport> {
        require(agent == null || (turnLease != null && !invocationId.isNullOrBlank()))
        val attemptToken = "acp-${AcpOpenAttemptSequence.incrementAndGet()}"
        val environment = channel().boundOwner(id) ?: run {
            AcpOpenDiag(attemptToken, "none", role = "worker", forward = "unknown").apply {
                ownerResult = "rejected"
                emitIfNeeded("offline")
            }
            throw AcpEnvironmentOfflineException(id.value)
        }
        // Route late receipts without a reverse index or a surviving WS-side handle.
        val bridgeId = (agent?.let { "${it.value}." } ?: "") + UUID.randomUUID().toString()
        val request = AcpOpenRequest(currentUser(), id, bridgeId, replicaId, agent?.value, invocationId, command, args, url)
        val route = Route(request, environment)
        val diag = AcpOpenDiag(
            attemptToken = attemptToken,
            bridgeToken = anonymousAcpBridgeToken(route.id),
            role = "worker",
            forward = if (environment.replicaId == replicaId) "local" else "remote",
        )
        diag.lastCompletedStage = "bound_owner"
        var openOutcome = "ok"
        var worker: kotlinx.coroutines.Job? = null
        try {
            val c2d = route.create("c2d")
            val d2c = try {
                route.create("d2c")
            } catch (failure: Throwable) {
                runCatching { c2d.cancel() }.onFailure(failure::addSuppressed)
                throw failure
            }
            diag.lastCompletedStage = "streams_created"
            val transport = RemoteAcpTransport(route.id, { bytes ->
                check(route.update("check") == "ready") { "ACP bridge is no longer writable." }
                c2d.send(bytes)
            }, d2c::consume, d2c::complete)
            val ready = CompletableDeferred<Unit>()
            worker = scope.launch(userContextElement(request.caller), start = CoroutineStart.UNDISPATCHED) {
                try {
                    currentCoroutineContext().ensureActive()
                    route.acquire(turnLease, diag)
                    diag.lastCompletedStage = "acquired"
                    check(route.update("check") == "opening")
                    diag.lastCompletedStage = "checked_opening"
                    channel().forwardAcpOpen(environment, request)
                    diag.lastCompletedStage = "forwarded"
                    bus.withSubscription(route.changes, capacity = 1) { signals ->
                        while (!transport.closed.isCompleted) {
                            when (val state = route.update("renew")) {
                                "opening" -> if (!diag.workerObservedReady) diag.lastCompletedStage = "renew_opening"
                                "ready" -> {
                                    if (!diag.workerObservedReady) {
                                        diag.workerObservedReady = true
                                        diag.lastCompletedStage = "worker_ready"
                                    }
                                    ready.complete(Unit)
                                }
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
            val readySignalled = withTimeoutOrNull(OpenTimeout) { ready.await() }
            if (readySignalled == null) {
                openOutcome = "timeout"
                error("The environment did not open its ACP bridge.")
            }
            if (!transport.isOpen) {
                openOutcome = "disconnected"
                error("ACP bridge disconnected during startup.")
            }
            diag.lastCompletedStage = "open_returned"
            return route.gen to transport
        } catch (failure: Throwable) {
            worker?.cancel()
            if (openOutcome == "ok") {
                openOutcome = when (failure) {
                    is AcpEnvironmentOfflineException -> "offline"
                    is CancellationException -> "cancelled"
                    else -> "failed_${failure::class.simpleName ?: "error"}"
                }
            }
            throw failure
        } finally {
            diag.emitIfNeeded(openOutcome)
        }
    }

    /** Called by the environment command pump. Never hold up sibling commands while waiting for Ready. */
    public fun openLocal(live: LiveAgentSession, request: AcpOpenRequest) {
        val diag = AcpOpenDiag(
            attemptToken = "acpl-${AcpOpenAttemptSequence.incrementAndGet()}",
            bridgeToken = anonymousAcpBridgeToken(request.bridgeId),
            role = "host",
            forward = if (request.workerReplicaId == replicaId) "local" else "remote",
        )
        if (live.environmentId != request.environmentId || !live.owner(replicaId).permits(request.caller)) {
            diag.ownerResult = "rejected"
            diag.emitIfNeeded("caller_or_env_rejected")
            return
        }
        if (!listening.get()) bind(turns)
        val route = Route(request, live.owner(replicaId))
        scope.launch(userContextElement(request.caller)) {
            var attached: EnvironmentAcpTransport? = null
            var credentialId: String? = null
            var claimed = false
            var startupSettled = false
            try {
                val bound = channel().boundOwner(route.env)
                if (bound != route.environment) {
                    diag.generationRelation = when {
                        bound == null -> "unknown"
                        bound.generation.value == route.gen -> "same"
                        bound.generation.value > route.gen -> "advanced"
                        else -> "unknown"
                    }
                    diag.ownerResult = "rejected"
                    startupSettled = true
                    diag.emitIfNeeded(if (bound == null) "owner_missing" else "owner_changed")
                    return@launch
                }
                diag.generationRelation = "same"
                val checkState = route.update("check")
                if (checkState != "opening") {
                    diag.ownerResult = if (checkState == "retiring") "retiring" else "rejected"
                    startupSettled = true
                    diag.emitIfNeeded("state_not_opening")
                    return@launch
                }
                diag.ownerResult = "opening"
                diag.lastCompletedStage = "precheck_ok"
                val c2d = route.claim("c2d")
                claimed = true
                val d2c = route.claim("d2c")
                diag.lastCompletedStage = "streams_claimed"
                val bridge = channel().attachAcpBridge(live, route.id, creditWindowChunks)
                attached = bridge
                diag.lastCompletedStage = "bridge_attached"
                val environment = request.agentId?.let { id ->
                    val credential = request.invocationId?.let { invocation ->
                        check(route.update("check") == "opening" && bridge.isOpen)
                        agentCliRegistry.issue(
                            AgentCliHostKey(AgentId(id), invocation, live.environmentId, live.generation),
                            ttl = 12.hours,
                        ).also { credentialId = it.credentialId }
                    }
                    diag.lastCompletedStage = "credential_issued"
                    mapOf(
                        "KODEX_AGENT_ID" to id.toString(),
                        KodexInvocationIdEnvironmentVariable to request.invocationId.orEmpty(),
                        "KODEX_BACKEND_URL" to request.backendUrl,
                        "KODEX_BACKEND_TOKEN" to credential?.plaintextToken.orEmpty(),
                    )
                }.orEmpty()
                withTimeout(OpenTimeout) {
                    check(channel().sendAcpOpen(live,
                        EnvironmentControlFrame.AcpBridgeOpen(live.generation, route.id, request.command, request.args, environment),
                    ) { channel().boundOwner(route.env) == route.environment && route.update("check") == "opening" })
                    diag.lastCompletedStage = "sent_to_daemon"
                    bridge.awaitReady()
                    diag.lastCompletedStage = "daemon_ready"
                }
                val readyWrite = route.update("ready")
                diag.readyWriteAccepted = if (readyWrite == "ready") "true" else "false"
                check(readyWrite == "ready" && (bridge.isOpen || bridge.cleanExit))
                diag.lastCompletedStage = "ready_written"
                startupSettled = true
                diag.emitIfNeeded("ok")
                coroutineScope {
                    val inbound = launch { bridge.relayFromDaemon(d2c::send) }
                    val ackObserver = launch { d2c.observeAcked(bridge::notifyAcked) }
                    val outbound = launch {
                        val receipt = c2d.consume { bytes ->
                            check(route.update("check") == "ready")
                            bridge.relayToDaemon(bytes)
                        }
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
                if (!startupSettled) {
                    startupSettled = true
                    val outcome = when (failure) {
                        is TimeoutCancellationException -> "timeout"
                        is CancellationException -> "cancelled"
                        else -> "failed_${failure::class.simpleName ?: "error"}"
                    }
                    diag.emitIfNeeded(outcome)
                }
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
                        if (route.agent != null && attached?.closed?.await()?.notifyDaemon != true) {
                            cleanup(route.id) { requestTermination(route.agent) }
                        }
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

    private fun ownerKey(agent: AgentId) = "$prefix:owner:${agent.value}"
    private suspend fun rawOwner(agent: AgentId): String? =
        redis.connectStrings().async().hget(ownerKey(agent), "owner").awaitRedisCancellable()

    private suspend fun lookup(
        agentId: AgentId, invocationId: String?, envId: String, generation: Long?, write: AcpProjectionWrite? = null,
        credentialProbe: Boolean = false,
    ): String? {
        val raw = rawOwner(agentId) ?: return null
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        if (owner.envId.value != envId || (generation != null && owner.gen != generation) ||
            (invocationId != null && owner.invocationId != invocationId) ||
            (write != null && (owner.bridgeId != write.bridgeId || owner.workerReplicaId != replicaId))
        ) return null
        val environment = owners.current(owner.envId)?.takeIf { it.generation.value == owner.gen } ?: return null
        // Credential liveness predates request binding. A detached publisher must match the exact
        // bridge and worker above. Neither path is allowed to read the configuration projection.
        if (!credentialProbe) {
            val caller = currentUserOrNull()
            if (caller == null && write == null || caller != null && !environment.permits(caller)) return null
        }
        val op = when {
            write != null -> "attach"
            invocationId == null -> "projection"
            else -> "lookup"
        }
        return command(ownerKey(agentId), owner.envId, op, raw, Json.encodeToString(environment),
            write?.attachment?.attachmentGeneration?.toString().orEmpty(), agentId,
            expected = write?.expectedAttachment?.toString().orEmpty(), revision = write?.configRev?.toString().orEmpty(),
            config = write?.let { Json.encodeToString(it.config) }.orEmpty(),
        ).takeIf { it.isNotEmpty() }
    }

    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        lookup(agentId, invocationId, envId, generation, credentialProbe = true) != null

    override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = lookup(agentId, invocationId, envId, generation)?.toLongOrNull()?.let {
        LiveAcpAttachment(agentId, invocationId, envId, generation, it)
    }

    override suspend fun publishAttachment(write: AcpProjectionWrite): Boolean = with(write.attachment) {
        require(write.configRev > 0 && attachmentGeneration > 0)
        lookup(agentId, invocationId, environmentId, connectionGeneration, write) == "ok"
    }

    override fun observeProjection(agentId: AgentId, environmentId: String): Flow<AcpConfigProjection?> = flow {
        if (channel().inventory.bindEnvironment(currentUser(), EnvironmentId(environmentId)) == null) {
            emit(null)
            return@flow
        }
        bus.withSubscription("${ownerKey(agentId)}:changes", capacity = 1) { signals ->
            while (currentCoroutineContext().isActive) {
                val raw = lookup(agentId, null, environmentId, null)
                emit(raw?.let { Json.decodeFromString<AcpConfigProjection>(it) })
                withTimeoutOrNull(5.seconds) { signals.receive() }
            }
        }
    }.retryWhen { failure, _ ->
        if (failure !is Exception) return@retryWhen false
        currentCoroutineContext().ensureActive()
        emit(null)
        delay(1.seconds)
        true
    }

    override suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement? {
        val raw = rawOwner(agentId) ?: return null
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        val turn = currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == agentId }
        return AcpProcessRetirement(owner.bridgeId, AcpRetirement {
            val result = command(ownerKey(agentId), owner.envId, "retire", raw, "",
                AcpBridgeCloseCause.LostOwner.diagnostic(owner.bridgeId), agentId, expected = turn?.lease?.value.orEmpty())
            if (result == "retiring") signalTermination(agentId, owner)
        })
    }

    private suspend fun signalTermination(agent: AgentId, owner: BridgeOwner) {
        val target = owners.current(owner.envId) ?: return
        if (target.replicaId == replicaId) requestTermination(agent)
        else redis.connectStrings().async().publish("$prefix:retire:${target.replicaId}", agent.value.toString()).awaitRedisCancellable()
    }

    private suspend fun requestTermination(agent: AgentId) {
        val raw = rawOwner(agent) ?: return
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        val target = owners.current(owner.envId) ?: return
        if (target.replicaId != replicaId || target.generation.value < owner.gen) return
        if (target.generation.value > owner.gen) {
            command(ownerKey(agent), owner.envId, "terminated", raw, Json.encodeToString(target), "", agent)
            return
        }
        if (command(ownerKey(agent), owner.envId, "pending", raw, Json.encodeToString(target), "", agent) == "retiring") {
            channel().requestAcpTermination(owner.envId, target.generation, owner.bridgeId)
        }
    }

    private suspend fun settleTermination(env: EnvironmentId, generation: Long, bridgeId: String) {
        val agent = bridgeId.substringBefore('.', "").toIntOrNull()?.takeIf { it >= 0 }?.let(::AgentId) ?: return
        val raw = rawOwner(agent) ?: return
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        if (owner.bridgeId != bridgeId || owner.envId != env || generation < owner.gen) return
        val target = owners.current(env)?.takeIf { it.generation.value == generation && it.replicaId == replicaId } ?: return
        command(ownerKey(agent), env, "terminated", raw, Json.encodeToString(target), "", agent)
    }

    private suspend fun command(
        key: String, env: EnvironmentId, op: String, owner: String, environment: String, value: String,
        agent: AgentId?, expected: String = "", revision: String = "", config: String = "",
    ): String = redis.connectStrings().evalLuaScript<String, String, String>(
        bridgeCommand, ScriptOutputType.VALUE, arrayOf(key, owners.key(env),
            "$turns:{${agent?.value}}:turn", "$turns:watchdog:active_turns"),
        arrayOf(op, owner, environment, value, BridgeLease.inWholeMilliseconds.toString(),
            agent?.value?.toString().orEmpty(), expected, revision, config),
    ) ?: error("Missing ACP directory response.")
}

// Compare serialized identities, not Lua numbers: both PG generations and attachment epochs are Long.
private val bridgeCommand = RedisLuaScript(
    """
    local k, env, turn, watchdog = unpack(KEYS)
    local op, owner, lease, value, ttl, agent, expected, rev, config = unpack(ARGV)
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    local function signal() redis.call('PUBLISH', k .. ':changes', '1') end
    local function authorized(id, cleanup)
        if agent == '' then return true end
        if not id or id == '' then return false end
        local raw = redis.call('GET', turn)
        local deadline = redis.call('ZSCORE', watchdog, agent)
        if not raw or not deadline or tonumber(deadline) <= now then return false end
        local active = cjson.decode(raw)
        return active.type == 'active' and active.leaseId == id and type(active.phase) == 'table'
            and type(active.phase.type) == 'string' and (cleanup or active.phase.type ~= 'cancelling')
    end
    local function renew()
        -- Only probes may disappear without a termination receipt. A bound process can
        -- outlive both the Worker heartbeat and the API that held its socket.
        redis.call('HSET', k, 'until', string.format('%.0f', now + ttl))
        if agent == '' then redis.call('PEXPIRE', k, ttl) else redis.call('PERSIST', k) end
    end
    local function retire(reason)
        if redis.call('HGET', k, 'state') ~= 'retiring' then
            redis.call('HDEL', k, 'attachment', 'config', 'configRev', 'until', 'openingTurn')
            redis.call('HSET', k, 'state', 'retiring', 'closed', reason)
            if agent ~= '' then redis.call('PERSIST', k) end
            signal()
        end
        return 'retiring'
    end
    local current = redis.call('HGET', k, 'owner')
    if op == 'create' then
        if redis.call('GET', env) ~= lease or not authorized(value) then return '' end
        if current then
            if current == owner then return redis.call('HGET', k, 'state') end
            if current ~= expected or agent == '' then return '' end
            if redis.call('HGET', k, 'lease') ~= lease then
                redis.call('DEL', k)
            else
                return retire('ACP bridge displaced by the active Turn')
            end
        end
        redis.call('HSET', k, 'owner', owner, 'state', 'opening', 'env', env, 'lease', lease, 'openingTurn', value)
        renew()
        signal()
        return 'opening'
    end
    if current ~= owner or redis.call('HGET', k, 'env') ~= env then return '' end
    if op == 'retire' and expected ~= '' and not authorized(expected, true) then return '' end
    if op == 'close' or op == 'retire' then return retire(value) end
    if redis.call('GET', env) ~= lease then return '' end
    local state = redis.call('HGET', k, 'state')
    if op == 'pending' then return state end
    if op == 'terminated' then
        -- A same-generation close can finish before the worker's close CAS. A new
        -- generation may only attest to an explicitly pending predecessor.
        if state ~= 'retiring' and redis.call('HGET', k, 'lease') ~= lease then return '' end
        redis.call('DEL', k)
        signal()
        return 'terminated'
    end
    if redis.call('HGET', k, 'lease') ~= lease then return '' end
    if state == 'retiring' then
        if op == 'check' or op == 'renew' then return redis.call('HGET', k, 'closed') end
        return ''
    end
    if tonumber(redis.call('HGET', k, 'until') or '0') <= now then return '' end
    local opening = redis.call('HGET', k, 'openingTurn')
    if opening and not authorized(opening) then return '' end
    if op == 'ready' then
        if state ~= 'opening' then return '' end
        redis.call('HSET', k, 'state', 'ready')
        signal()
        return 'ready'
    end
    if op == 'renew' then renew() end
    if op == 'check' or op == 'renew' then return state end
    if state ~= 'ready' then return '' end
    local attachment = redis.call('HGET', k, 'attachment')
    if op == 'lookup' then return attachment or 'process' end
    if op == 'projection' then return attachment and redis.call('HGET', k, 'config') or '' end
    if op ~= 'attach' then return '' end
    local old = redis.call('HGET', k, 'configRev') or '0'
    if old == rev and attachment == value and redis.call('HGET', k, 'config') == config then return 'ok' end
    if (attachment or '') ~= expected or #rev < #old or (#rev == #old and rev <= old) then return '' end
    redis.call('HDEL', k, 'openingTurn')
    redis.call('HSET', k, 'attachment', value, 'configRev', rev, 'config', config)
    signal()
    return 'ok'
    """.trimIndent(),
)
