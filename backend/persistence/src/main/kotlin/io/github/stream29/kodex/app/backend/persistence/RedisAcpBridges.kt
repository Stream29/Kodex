package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpConfigProjection
import io.github.stream29.kodex.acp.backend.AcpVersionedConfigProjection
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.acp.backend.AcpProcessRetirement
import io.github.stream29.kodex.acp.backend.AcpProjectionWrite
import io.github.stream29.kodex.acp.backend.RemoteAcpBridgeTransport
import io.github.stream29.kodex.acp.backend.projectionHash
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.contract.AcpCallPin
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.acpCompactWriteStepSha256
import io.github.stream29.kodex.acp.contract.acpConfigWriteStepSha256
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.redis.DefaultTurnExecutionKeyPrefix
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpRawByteChunk
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxAcpCredentialTtlMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.env.protocol.encodeAcpRawChunks
import io.github.stream29.kodex.environment.host.AcpFormalWriteAdmission
import io.github.stream29.kodex.environment.host.CommandClaim
import io.github.stream29.kodex.environment.host.CommandPeek
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.LiveAgentSession
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger {}
private val EventStreamLease = 30.seconds
private val CleanupTimeout = 10.seconds
private val RetireWaitTimeout = 2.seconds
private const val CtrlReplyGraceMillis: Long = 2_000L
private const val CtrlCancelGraceMillis: Long = 1_500L
private const val CtrlAcquireTimeoutMillis: Long = 40_000L
private const val CtrlStageChunkTimeoutMillis: Long = 15_000L
private const val CtrlCleanupTimeoutMillis: Long = 2_000L
private const val CtrlPublishTimeoutMillis: Long = 5_000L
private const val CtrlReplyTtlMillis: Long = 15_000L
private const val CtrlQueueTtlPaddingMillis: Long = 5_000L
private const val CtrlRecheckIntervalMillis: Long = 500L
private const val CtrlDrainBatchLimit: Int = 64
private const val CtrlMaxConcurrentStageChunks: Int = 32
private const val RemoteStageIdleTimeoutNanos: Long = 30_000_000_000L
private const val MaxRetiredBridgeIdsPerObserver: Int = 256
private const val VersionedProjectionStaleOwnerMarker: String = "stale_owner"

private fun acpSha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

@Serializable
internal data class AcpCtrlEnvelope(
    val reqId: String,
    val envId: EnvironmentId,
    val expectedOwner: EnvironmentOwner,
    val callerReplicaId: String,
    val caller: UserContext? = null,
    val request: AcpCtrlRequest,
) {
    override fun toString(): String =
        "AcpCtrlEnvelope(reqId=$reqId, envId=${envId.value}, callerReplicaId=$callerReplicaId, request=$request)"
}

@Serializable
internal sealed interface AcpCtrlRequest {
    val isPriority: Boolean get() = false

    @Serializable
    @SerialName("probe")
    data class Probe(
        val probeId: String,
        val command: String,
        val args: List<String>,
        val cwd: String,
        val timeoutMs: Long,
    ) : AcpCtrlRequest {
        override fun toString(): String = "Probe(probeId=$probeId, argsCount=${args.size}, timeoutMs=$timeoutMs)"
    }

    @Serializable
    @SerialName("acquire")
    data class Acquire(
        val target: AcpLocalTarget,
        val mode: AcpLocalAcquireMode,
    ) : AcpCtrlRequest {
        init {
            require(mode !is AcpLocalAcquireMode.Open || mode.environment.isEmpty()) {
                "Plaintext ACP launch credentials must never cross Redis."
            }
        }

        override fun toString(): String = "Acquire(target=$target, mode=$mode)"
    }

    @Serializable
    @SerialName("stage_chunk")
    data class StageChunk(
        val binding: AcpCallBinding,
        val stageId: String,
        val chunkSeq: Long,
        val chunkOffset: Int,
        val totalBytes: Int,
        val isLastChunk: Boolean,
        val payloadBase64: String,
    ) : AcpCtrlRequest {
        override fun toString(): String =
            "StageChunk(call=${binding.call}, stageId=$stageId, seq=$chunkSeq, total=$totalBytes, last=$isLastChunk)"
    }

    @Serializable
    @SerialName("abort_stage")
    data class AbortStage(
        val call: AcpCallIdentity,
        val attachmentGeneration: Long,
        val stageId: String,
    ) : AcpCtrlRequest {
        override val isPriority: Boolean get() = true
        override fun toString(): String = "AbortStage(call=$call, stageId=$stageId)"
    }

    @Serializable
    @SerialName("authorize_prompt")
    data class AuthorizePrompt(
        val binding: AcpCallBinding,
        val stageId: String,
        val step: AcpWriteStep,
        val writeTimeoutMs: Long,
    ) : AcpCtrlRequest {
        init {
            require(stageId.isNotBlank())
            require(step.kind != AcpWriteKind.Configure && step.matchesPurpose(binding.call.pin))
            require(writeTimeoutMs in 1L..MaxAcpLocalOperationTimeoutMillis)
        }

        override fun toString(): String =
            "AuthorizePrompt(binding=$binding, stageId=$stageId, step=${step.index}, kind=${step.kind})"
    }

    @Serializable
    @SerialName("cancel_prompt")
    data class CancelPrompt(
        val binding: AcpCallBinding,
        val cancelSeq: Int,
        val cancelUnfencedConfirmed: Boolean,
        val allowCancellingPhase: Boolean,
    ) : AcpCtrlRequest {
        override val isPriority: Boolean get() = true
        override fun toString(): String =
            "CancelPrompt(binding=$binding, cancelSeq=$cancelSeq, fenced=$cancelUnfencedConfirmed, allowCancelling=$allowCancellingPhase)"
    }

    @Serializable
    @SerialName("write_config")
    data class WriteConfig(
        val binding: AcpCallBinding,
        val opId: String,
        val configId: String,
        val value: String,
        val step: AcpWriteStep,
        val timeoutMs: Long,
    ) : AcpCtrlRequest {
        init {
            require(opId.isNotBlank() && configId.isNotBlank())
            require(step.kind == AcpWriteKind.Configure && step.matchesPurpose(binding.call.pin))
            require(timeoutMs in 1L..MaxAcpLocalOperationTimeoutMillis)
        }

        override fun toString(): String =
            "WriteConfig(binding=$binding, opId=$opId, configId=$configId, step=${step.index})"
    }

    @Serializable
    @SerialName("release")
    data class Release(
        val call: AcpCallIdentity,
        val attachmentGeneration: Long?,
        val retireAfterUse: Boolean,
    ) : AcpCtrlRequest {
        override val isPriority: Boolean get() = true
        override fun toString(): String =
            "Release(call=$call, attachmentGeneration=$attachmentGeneration, retire=$retireAfterUse)"
    }

    @Serializable
    @SerialName("publish_projection")
    data class PublishProjection(
        val bridgeId: String,
        val agentId: AgentId,
        val invocationId: String,
        val environmentId: String,
        val connectionGeneration: Long,
        val attachmentGeneration: Long,
        val expectedAttachment: Long?,
        val configRev: Long,
        val config: AcpConfigProjection,
    ) : AcpCtrlRequest {
        override fun toString(): String =
            "PublishProjection(bridgeId=$bridgeId, agent=$agentId, configRev=$configRev)"
    }
}

@Serializable
internal sealed interface AcpCtrlReply {
    @Serializable
    @SerialName("probe_result")
    data class ProbeResult(val outcome: AcpLocalProbeOutcome) : AcpCtrlReply

    @Serializable
    @SerialName("acquire_result")
    data class AcquireResult(val outcome: AcpLocalAcquireOutcome) : AcpCtrlReply

    @Serializable
    @SerialName("stage_chunk_accepted")
    data object StageChunkAccepted : AcpCtrlReply

    @Serializable
    @SerialName("stage_result")
    data class StageResult(val outcome: AcpLocalStageOutcome) : AcpCtrlReply

    @Serializable
    @SerialName("ack")
    data object Ack : AcpCtrlReply

    @Serializable
    @SerialName("authorize_result")
    data class AuthorizeResult(val authorized: Boolean, val reason: String? = null) : AcpCtrlReply

    @Serializable
    @SerialName("cancel_result")
    data class CancelResult(val status: AcpLocalCancelStatus) : AcpCtrlReply

    @Serializable
    @SerialName("config_result")
    data class ConfigResult(val outcome: AcpLocalConfigOutcome) : AcpCtrlReply

    @Serializable
    @SerialName("publish_result")
    data class PublishResult(val published: Boolean) : AcpCtrlReply
}

private sealed interface CtrlForwardResult {
    data class Replied(val reply: AcpCtrlReply) : CtrlForwardResult
    data class OwnerChanged(val currentOwner: EnvironmentOwner?, val stage: String, val claimed: Boolean) : CtrlForwardResult
    data class TimedOut(val targetReplicaId: String, val timeoutMs: Long, val claimed: Boolean) : CtrlForwardResult
    data class Failed(val message: String, val claimed: Boolean) : CtrlForwardResult
}

/** Only launch coordinates cross Redis. Plaintext CLI tokens never enter Redis or logs. */
@Serializable
internal data class BridgeOwner(
    val bridgeId: String,
    val workerReplicaId: String,
    val invocationId: String?,
    val envId: EnvironmentId,
    val gen: Long,
)

/**
 * Single per-Agent ACP process directory, bounded event-stream relay, and stateless local
 * call/probe client backed by the WS owner. Bound processes depend on the full environment
 * lease and Daemon 12h credential expiry rather than Worker 30s renewals.
 */
public class RedisAcpBridges(
    private val channel: () -> EnvironmentChannel,
    private val owners: RedisEnvironmentOwnerDirectory,
    private val agentCliRegistry: AgentCliCredentialRegistry,
    private val scope: CoroutineScope,
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    namespace: String,
    private val replicaId: String,
    private val backendUrlProvider: () -> String = { "" },
    turnKeyPrefix: String = DefaultTurnExecutionKeyPrefix,
) : RemoteAcpBridgeTransport {
    private val prefix = "${namespace.trimEnd(':')}:acp"
    @Volatile private var turns = normalizeTurnKeyPrefix(turnKeyPrefix)

    private fun normalizeTurnKeyPrefix(raw: String): String {
        val normalized = raw.trimEnd(':')
        require(normalized == DefaultTurnExecutionKeyPrefix) {
            "v0.24.0 Redis ACP bridge turnKeyPrefix is fixed to '$DefaultTurnExecutionKeyPrefix' " +
                "(refusing legacy or custom prefix '$normalized')."
        }
        require(
            normalized != prefix &&
                !normalized.startsWith("$prefix:") &&
                !prefix.startsWith("$normalized:"),
        ) { "Redis ACP prefix ('$prefix') and turnKeyPrefix ('$normalized') must not overlap." }
        return normalized
    }
    private val listening = AtomicBoolean()
    private val eventStreams = RedisAcpEventStream(redis, bus, prefix, AcpStreamCreditWindowChunks)
    private val sameReplicaEventStreams =
        ConcurrentHashMap<ExecutionCallId, Channel<EnvironmentControlFrame.AcpLocalEventChunk>>()
    private val crossReplicaEntryIds = ConcurrentHashMap<ExecutionCallId, ConcurrentSkipListMap<Long, String>>()
    private val activeLocalRelays = ConcurrentHashMap<ExecutionCallId, Pair<AcpCallBinding, Job>>()
    private data class RemoteStageKey(val callId: ExecutionCallId, val stageId: String)
    private data class RemoteStageEntry(val live: LiveAgentSession, val binding: AcpCallBinding, val deadlineNanos: Long)
    private val remoteStageDeadlines = ConcurrentHashMap<RemoteStageKey, RemoteStageEntry>()
    private val ctrlStagePermits = Semaphore(CtrlMaxConcurrentStageChunks)
    private val ctrlReplyLock = Any()
    private var activeCtrlReplySub: CtrlReplySubscription? = null

    private val ctrlReplyChannelPrefix = "$prefix:ctrl:reply:"
    private fun ctrlInboxChannel(targetReplicaId: String): String = "$prefix:ctrl:in:$targetReplicaId"
    private fun ctrlQueueKey(targetReplicaId: String): String = "$prefix:ctrl:q:$targetReplicaId"
    private fun ctrlPriorityQueueKey(targetReplicaId: String): String = "$prefix:ctrl:pq:$targetReplicaId"
    private fun ctrlRequestKey(targetReplicaId: String, reqId: String): String = "$prefix:ctrl:req:$targetReplicaId:$reqId"
    private fun ctrlReplyKey(reqId: String): String = "$prefix:ctrl:reply:$reqId"

    private class CtrlReplySubscription {
        val ready = CompletableDeferred<Unit>()
        val busClosed = CompletableDeferred<Unit>()
        val waiters = ConcurrentHashMap<String, Channel<Unit>>()
        var closed = false

        fun onEvent(event: RedisPubSubEvent) {
            when (event) {
                is RedisPubSubEvent.Message -> waiters[event.payload]?.trySend(Unit)
                RedisPubSubEvent.Reconnected -> waiters.values.forEach { it.trySend(Unit) }
            }
        }
    }

    private fun ctrlReplySubscription(): CtrlReplySubscription {
        val sub = synchronized(ctrlReplyLock) {
            activeCtrlReplySub?.let { return it }
            CtrlReplySubscription().also { activeCtrlReplySub = it }
        }
        val job = scope.launch {
            try {
                bus.withSubscription("$ctrlReplyChannelPrefix$replicaId", onEvent = sub::onEvent, onClose = { sub.busClosed.complete(Unit) }) {
                    sub.ready.complete(Unit)
                    try {
                        sub.busClosed.await()
                    } finally {
                        closeCtrlReplySubscription(sub)
                    }
                }
            } catch (failure: Throwable) {
                closeCtrlReplySubscription(sub)
                if (!sub.ready.completeExceptionally(failure)) throw failure
            }
        }
        job.invokeOnCompletion { failure ->
            if (failure != null) {
                closeCtrlReplySubscription(sub)
                sub.ready.completeExceptionally(failure)
            }
        }
        return sub
    }

    private fun closeCtrlReplySubscription(sub: CtrlReplySubscription) {
        val waiters = synchronized(ctrlReplyLock) {
            if (sub.closed) return
            sub.closed = true
            if (activeCtrlReplySub === sub) activeCtrlReplySub = null
            ArrayList(sub.waiters.values).also { sub.waiters.clear() }
        }
        waiters.forEach { it.close() }
    }

    /** Install before accepting sockets so retirement wakeups, cross-replica controls, and Terminated receipts converge. */
    public fun bind(turnKeyPrefix: String) {
        turns = normalizeTurnKeyPrefix(turnKeyPrefix)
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
        scope.launch {
            while (isActive) {
                val drainSignals = Channel<Unit>(Channel.CONFLATED)
                val busClosed = CompletableDeferred<Unit>()
                try {
                    bus.withSubscription(
                        ctrlInboxChannel(replicaId),
                        onEvent = { event ->
                            when (event) {
                                is RedisPubSubEvent.Message -> {
                                    val reqId = event.payload
                                    if (reqId.isNotBlank()) {
                                        scope.launch { handleCtrlMessage(reqId) }
                                    }
                                }
                                RedisPubSubEvent.Reconnected -> drainSignals.trySend(Unit)
                            }
                        },
                        onClose = { busClosed.complete(Unit) },
                    ) {
                        drainCtrlQueues()
                        val drainer = launch {
                            for (ignored in drainSignals) {
                                drainCtrlQueues()
                            }
                        }
                        try {
                            busClosed.await()
                        } finally {
                            drainer.cancel()
                        }
                    }
                    break
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    logger.warn { "Retrying ACP control inbox subscription: ${failure::class.simpleName}" }
                    delay(500L)
                } finally {
                    drainSignals.close()
                }
            }
        }
    }

    private suspend fun drainCtrlQueues() {
        try {
            val reqIds = redis.connectStrings().evalLuaScript<String, String, List<String>>(
                peekCtrlQueues,
                ScriptOutputType.MULTI,
                arrayOf(ctrlPriorityQueueKey(replicaId), ctrlQueueKey(replicaId)),
                arrayOf(CtrlDrainBatchLimit.toString()),
            ).orEmpty()
            for (reqId in reqIds) {
                if (reqId.isNotBlank()) {
                    scope.launch { handleCtrlMessage(reqId) }
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            logger.warn { "Failed to drain ACP control queues: ${failure::class.simpleName}" }
        }
    }

    private data class ClaimedCtrlPayload(val payload: String, val remainingTtlMs: Long)

    private suspend fun claimCtrlPayload(reqId: String): ClaimedCtrlPayload? {
        val parts = redis.connectStrings().evalLuaScript<String, String, List<String>>(
            claimCtrlRequest,
            ScriptOutputType.MULTI,
            arrayOf(ctrlRequestKey(replicaId, reqId), ctrlQueueKey(replicaId), ctrlPriorityQueueKey(replicaId)),
            arrayOf(reqId),
        ) ?: return null
        val payload = parts.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: return null
        val remainingTtlMs = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        return ClaimedCtrlPayload(payload, remainingTtlMs)
    }

    private suspend fun writeCtrlReply(callerReplicaId: String, reqId: String, reply: AcpCtrlReply) {
        val encoded = Json.encodeToString(AcpCtrlReply.serializer(), reply)
        redis.connectStrings().evalLuaScript<String, String, String>(
            writeCtrlReplyScript,
            ScriptOutputType.VALUE,
            arrayOf(ctrlReplyKey(reqId)),
            arrayOf(encoded, CtrlReplyTtlMillis.toString(), "$ctrlReplyChannelPrefix$callerReplicaId", reqId),
        )
    }

    private suspend fun handleCtrlMessage(reqId: String) {
        val claimed = try {
            claimCtrlPayload(reqId) ?: return
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            logger.warn { "Could not claim ACP control request '$reqId': ${failure::class.simpleName}" }
            return
        }
        val envelope = try {
            Json.decodeFromString(AcpCtrlEnvelope.serializer(), claimed.payload)
        } catch (failure: Exception) {
            logger.warn { "Dropping malformed ACP control request '$reqId': ${failure::class.simpleName}" }
            return
        }
        val reply = try {
            dispatchCtrlEnvelope(envelope, claimed.remainingTtlMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn { "ACP control request failed ($envelope): ${failure::class.simpleName}" }
            failureReplyFor(envelope.request, failure.message ?: failure::class.simpleName.orEmpty())
        }
        try {
            writeCtrlReply(envelope.callerReplicaId, envelope.reqId, reply)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            logger.warn { "Could not write ACP control reply for '$reqId': ${failure::class.simpleName}" }
        }
    }

    private fun failureReplyFor(request: AcpCtrlRequest, message: String): AcpCtrlReply = when (request) {
        is AcpCtrlRequest.Probe -> AcpCtrlReply.ProbeResult(AcpLocalProbeOutcome.Failed("relay", message, retryable = false))
        is AcpCtrlRequest.Acquire -> AcpCtrlReply.AcquireResult(AcpLocalAcquireOutcome.Failed("relay", message, retryable = false))
        is AcpCtrlRequest.StageChunk -> AcpCtrlReply.StageResult(AcpLocalStageOutcome.Rejected(request.stageId, "relay", message, retryable = false))
        is AcpCtrlRequest.AbortStage -> AcpCtrlReply.Ack
        is AcpCtrlRequest.AuthorizePrompt -> AcpCtrlReply.AuthorizeResult(false, "relay_error")
        is AcpCtrlRequest.CancelPrompt -> AcpCtrlReply.CancelResult(AcpLocalCancelStatus.Stale)
        is AcpCtrlRequest.WriteConfig -> AcpCtrlReply.ConfigResult(AcpLocalConfigOutcome.Rejected("relay", message, retryable = false))
        is AcpCtrlRequest.Release -> AcpCtrlReply.Ack
        is AcpCtrlRequest.PublishProjection -> AcpCtrlReply.PublishResult(false)
    }

    private suspend fun dispatchCtrlEnvelope(envelope: AcpCtrlEnvelope, remainingQueueTtlMs: Long): AcpCtrlReply {
        val expected = envelope.expectedOwner
        if (expected.replicaId != replicaId) {
            return ownerMismatchReply(envelope.request, disconnected = true)
        }
        val live = channel().currentLiveSession(envelope.envId)?.takeIf { it.owner(replicaId) == expected }
            ?: return ownerMismatchReply(envelope.request, disconnected = true)
        val req = envelope.request
        return when (req) {
            is AcpCtrlRequest.AbortStage -> {
                remoteStageDeadlines.remove(RemoteStageKey(req.call.callId, req.stageId))
                channel().abortAcpStage(live, req.call, req.attachmentGeneration, req.stageId)
                AcpCtrlReply.Ack
            }
            is AcpCtrlRequest.Release -> {
                remoteStageDeadlines.keys.removeIf { it.callId == req.call.callId }
                sealCallLedger(req.call, req.attachmentGeneration)
                channel().releaseAcpLocal(live, req.call, req.attachmentGeneration, req.retireAfterUse)
                if (req.retireAfterUse) {
                    withContext(NonCancellable) {
                        retireMatchingBridge(req.call)
                    }
                }
                AcpCtrlReply.Ack
            }
            is AcpCtrlRequest.PublishProjection -> {
                val caller = envelope.caller
                if (caller != null && !expected.permits(caller)) {
                    return AcpCtrlReply.PublishResult(false)
                }
                val write = AcpProjectionWrite(
                    bridgeId = req.bridgeId,
                    attachment = LiveAcpAttachment(
                        req.agentId, req.invocationId, req.environmentId,
                        req.connectionGeneration, req.attachmentGeneration,
                    ),
                    expectedAttachment = req.expectedAttachment,
                    configRev = req.configRev,
                    config = req.config,
                )
                val published = if (caller != null) {
                    withContext(userContextElement(caller)) { publishAttachmentLocal(write, expected) }
                } else {
                    publishAttachmentLocal(write, expected)
                }
                AcpCtrlReply.PublishResult(published)
            }
            is AcpCtrlRequest.Probe -> {
                val caller = envelope.caller ?: return AcpCtrlReply.ProbeResult(AcpLocalProbeOutcome.Disconnected)
                if (!expected.permits(caller)) return AcpCtrlReply.ProbeResult(AcpLocalProbeOutcome.Disconnected)
                val outcome = withContext(userContextElement(caller)) {
                    channel().probeAcpLocal(
                        live = live,
                        probeId = req.probeId,
                        command = req.command,
                        args = req.args,
                        cwd = req.cwd,
                        timeoutMs = req.timeoutMs,
                    )
                }
                AcpCtrlReply.ProbeResult(outcome)
            }
            is AcpCtrlRequest.Acquire -> {
                val caller = envelope.caller ?: return AcpCtrlReply.AcquireResult(AcpLocalAcquireOutcome.Stale)
                if (!expected.permits(caller)) return AcpCtrlReply.AcquireResult(AcpLocalAcquireOutcome.Stale)
                val outcome = withContext(userContextElement(caller) + AcpTurn(req.target.call.agentId, TurnLeaseId(req.target.call.turnLeaseId))) {
                    acquireLocalOnOwner(expected, live, req.target, req.mode)
                }
                AcpCtrlReply.AcquireResult(outcome)
            }
            is AcpCtrlRequest.StageChunk -> ctrlStagePermits.withPermit {
                val caller = envelope.caller ?: return@withPermit AcpCtrlReply.StageResult(AcpLocalStageOutcome.Stale(req.stageId))
                if (!expected.permits(caller)) return@withPermit AcpCtrlReply.StageResult(AcpLocalStageOutcome.Stale(req.stageId))
                if (req.binding.call.pin.compactCommandId != null) {
                    remoteStageDeadlines.remove(RemoteStageKey(req.binding.call.callId, req.stageId))
                    return@withPermit AcpCtrlReply.StageResult(
                        AcpLocalStageOutcome.Rejected(
                            req.stageId, "purpose_mismatch", "Native /compact call must not stage prompt parts.", retryable = false,
                        ),
                    )
                }
                val authorized = withContext(userContextElement(caller)) {
                    isStageAllowedOnRedis(expected, req.binding)
                }
                if (!authorized) {
                    remoteStageDeadlines.remove(RemoteStageKey(req.binding.call.callId, req.stageId))
                    return@withPermit AcpCtrlReply.StageResult(AcpLocalStageOutcome.Stale(req.stageId))
                }
                val stageKey = RemoteStageKey(req.binding.call.callId, req.stageId)
                val chunk = AcpRawByteChunk(req.chunkOffset, req.totalBytes, req.isLastChunk, req.payloadBase64)
                val outcome = withContext(userContextElement(caller)) {
                    channel().stageAcpPromptChunk(
                        live = live,
                        binding = req.binding,
                        stageId = req.stageId,
                        chunkSeq = req.chunkSeq,
                        chunk = chunk,
                    )
                }
                if (outcome != null) {
                    remoteStageDeadlines.remove(stageKey)
                    AcpCtrlReply.StageResult(outcome)
                } else {
                    remoteStageDeadlines[stageKey] = RemoteStageEntry(live, req.binding, System.nanoTime() + RemoteStageIdleTimeoutNanos)
                    AcpCtrlReply.StageChunkAccepted
                }
            }
            is AcpCtrlRequest.AuthorizePrompt -> {
                val caller = envelope.caller ?: return AcpCtrlReply.AuthorizeResult(false, "unauthorized")
                if (!expected.permits(caller)) return AcpCtrlReply.AuthorizeResult(false, "unauthorized")
                val effectiveTimeoutMs = minOf(req.writeTimeoutMs, remainingQueueTtlMs)
                if (effectiveTimeoutMs <= 0L) return AcpCtrlReply.AuthorizeResult(false, "timeout")
                val ok = withContext(userContextElement(caller)) {
                    authorizePromptOnOwner(
                        owner = expected,
                        live = live,
                        binding = req.binding,
                        stageId = req.stageId,
                        step = req.step,
                        writeTimeoutMs = effectiveTimeoutMs,
                        sameReplica = false,
                    )
                }
                AcpCtrlReply.AuthorizeResult(ok, if (ok) null else "rejected")
            }
            is AcpCtrlRequest.CancelPrompt -> {
                val caller = envelope.caller ?: return AcpCtrlReply.CancelResult(AcpLocalCancelStatus.Stale)
                if (!expected.permits(caller)) return AcpCtrlReply.CancelResult(AcpLocalCancelStatus.Stale)
                val status = withContext(userContextElement(caller)) {
                    cancelPromptOnOwner(
                        owner = expected,
                        live = live,
                        binding = req.binding,
                        cancelSeq = req.cancelSeq,
                        cancelUnfencedConfirmed = req.cancelUnfencedConfirmed,
                        allowCancellingPhase = req.allowCancellingPhase,
                    )
                }
                AcpCtrlReply.CancelResult(status)
            }
            is AcpCtrlRequest.WriteConfig -> {
                val caller = envelope.caller ?: return AcpCtrlReply.ConfigResult(AcpLocalConfigOutcome.Stale)
                if (!expected.permits(caller)) return AcpCtrlReply.ConfigResult(AcpLocalConfigOutcome.Stale)
                val effectiveTimeoutMs = minOf(req.timeoutMs, remainingQueueTtlMs)
                if (effectiveTimeoutMs <= 0L) {
                    return AcpCtrlReply.ConfigResult(
                        AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired in relay queue.", retryable = false),
                    )
                }
                val outcome = withContext(userContextElement(caller)) {
                    writeConfigOnOwner(
                        owner = expected,
                        live = live,
                        binding = req.binding,
                        opId = req.opId,
                        configId = req.configId,
                        value = req.value,
                        step = req.step,
                        timeoutMs = effectiveTimeoutMs,
                    )
                }
                AcpCtrlReply.ConfigResult(outcome)
            }
        }
    }

    private fun ownerMismatchReply(request: AcpCtrlRequest, disconnected: Boolean): AcpCtrlReply = when (request) {
        is AcpCtrlRequest.Probe -> AcpCtrlReply.ProbeResult(AcpLocalProbeOutcome.Disconnected)
        is AcpCtrlRequest.Acquire -> AcpCtrlReply.AcquireResult(
            if (disconnected) AcpLocalAcquireOutcome.Disconnected else AcpLocalAcquireOutcome.Stale,
        )
        is AcpCtrlRequest.StageChunk -> AcpCtrlReply.StageResult(AcpLocalStageOutcome.Stale(request.stageId))
        is AcpCtrlRequest.AbortStage -> AcpCtrlReply.Ack
        is AcpCtrlRequest.AuthorizePrompt -> AcpCtrlReply.AuthorizeResult(false, "owner_offline")
        is AcpCtrlRequest.CancelPrompt -> AcpCtrlReply.CancelResult(AcpLocalCancelStatus.Stale)
        is AcpCtrlRequest.WriteConfig -> AcpCtrlReply.ConfigResult(
            if (disconnected) AcpLocalConfigOutcome.Disconnected else AcpLocalConfigOutcome.Stale,
        )
        is AcpCtrlRequest.Release -> AcpCtrlReply.Ack
        is AcpCtrlRequest.PublishProjection -> AcpCtrlReply.PublishResult(false)
    }

    private suspend fun getDelCtrlReply(reqId: String): String? =
        redis.connectStrings().evalLuaScript<String, String, String>(
            getDelReplyScript,
            ScriptOutputType.VALUE,
            arrayOf(ctrlReplyKey(reqId)),
            emptyArray(),
        )

    private suspend fun retractCtrl(targetReplicaId: String, reqId: String): Boolean =
        redis.connectStrings().evalLuaScript<String, String, Long>(
            retractCtrlRequest,
            ScriptOutputType.INTEGER,
            arrayOf(
                ctrlRequestKey(targetReplicaId, reqId),
                ctrlQueueKey(targetReplicaId),
                ctrlPriorityQueueKey(targetReplicaId),
            ),
            arrayOf(reqId),
        ) == 1L

    private suspend fun forwardCtrl(
        envId: EnvironmentId,
        expectedOwner: EnvironmentOwner,
        request: AcpCtrlRequest,
        timeoutMs: Long,
        caller: UserContext? = currentUserOrNull(),
        requestTtlMs: Long = timeoutMs,
    ): CtrlForwardResult {
        val targetReplica = expectedOwner.replicaId
        if (targetReplica.isBlank() || ':' in targetReplica) {
            return CtrlForwardResult.Failed("Invalid WS owner replica ID.", claimed = false)
        }
        val boundedTimeout = timeoutMs.coerceAtLeast(1L)
        val boundedRequestTtl = requestTtlMs.coerceIn(1L, boundedTimeout)
        val reqId = UUID.randomUUID().toString()
        val envelope = AcpCtrlEnvelope(reqId, envId, expectedOwner, replicaId, caller, request)
        val encoded = Json.encodeToString(AcpCtrlEnvelope.serializer(), envelope)
        val queueKey = if (request.isPriority) ctrlPriorityQueueKey(targetReplica) else ctrlQueueKey(targetReplica)
        val queueTtl = maxOf(boundedTimeout, 1_000L) + CtrlQueueTtlPaddingMillis
        val sub = ctrlReplySubscription()
        try {
            sub.ready.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return CtrlForwardResult.Failed("Control reply subscription unavailable: ${failure::class.simpleName}", claimed = false)
        }
        val wakeup = Channel<Unit>(Channel.CONFLATED)
        val registered = synchronized(ctrlReplyLock) {
            if (sub.closed || sub.busClosed.isCompleted) false
            else {
                sub.waiters[reqId] = wakeup
                true
            }
        }
        if (!registered) {
            wakeup.close()
            return CtrlForwardResult.Failed("Control reply subscription closed.", claimed = false)
        }
        var enqueued = false
        var settled = false
        try {
            val enqueueStatus = redis.connectStrings().evalLuaScript<String, String, String>(
                enqueueCtrlRequest,
                ScriptOutputType.VALUE,
                arrayOf(owners.key(envId), ctrlRequestKey(targetReplica, reqId), queueKey),
                arrayOf(
                    Json.encodeToString(expectedOwner),
                    reqId,
                    encoded,
                    boundedRequestTtl.toString(),
                    ctrlInboxChannel(targetReplica),
                    queueTtl.toString(),
                ),
            )
            if (enqueueStatus == "owner_changed") {
                val current = runCatching { owners.current(envId) }.getOrNull()
                return CtrlForwardResult.OwnerChanged(
                    currentOwner = current,
                    stage = if (current == null) "owner_offline" else "owner_switched",
                    claimed = false,
                )
            }
            if (enqueueStatus != "ok") {
                return CtrlForwardResult.Failed("Unexpected control enqueue result: $enqueueStatus", claimed = false)
            }
            enqueued = true
            val deadlineNanos = System.nanoTime() + boundedTimeout * 1_000_000L
            while (true) {
                currentCoroutineContext().ensureActive()
                val rawReply = getDelCtrlReply(reqId)
                if (rawReply != null) {
                    settled = true
                    return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), rawReply))
                }
                val current = owners.current(envId)
                if (current != expectedOwner) {
                    val lastReply = getDelCtrlReply(reqId)
                    if (lastReply != null) {
                        settled = true
                        return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), lastReply))
                    }
                    val retracted = retractCtrl(targetReplica, reqId)
                    settled = true
                    val afterRetract = if (!retracted) getDelCtrlReply(reqId) else null
                    if (afterRetract != null) {
                        return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), afterRetract))
                    }
                    return CtrlForwardResult.OwnerChanged(
                        currentOwner = current,
                        stage = if (current == null) "owner_offline" else "owner_switched",
                        claimed = !retracted,
                    )
                }
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0L) {
                    val lastReply = getDelCtrlReply(reqId)
                    if (lastReply != null) {
                        settled = true
                        return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), lastReply))
                    }
                    val retracted = retractCtrl(targetReplica, reqId)
                    settled = true
                    val afterRetract = if (!retracted) getDelCtrlReply(reqId) else null
                    if (afterRetract != null) {
                        return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), afterRetract))
                    }
                    return CtrlForwardResult.TimedOut(targetReplica, boundedTimeout, claimed = !retracted)
                }
                val waitMs = minOf(remainingMs, CtrlRecheckIntervalMillis)
                val event = withTimeoutOrNull(waitMs) { wakeup.receiveCatching() }
                if (event?.isClosed == true) {
                    val lastReply = getDelCtrlReply(reqId)
                    if (lastReply != null) {
                        settled = true
                        return CtrlForwardResult.Replied(Json.decodeFromString(AcpCtrlReply.serializer(), lastReply))
                    }
                    val retracted = retractCtrl(targetReplica, reqId)
                    settled = true
                    return CtrlForwardResult.Failed("Control reply subscription closed.", claimed = !retracted)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val retracted = if (enqueued && !settled) {
                withContext(NonCancellable) { runCatching { retractCtrl(targetReplica, reqId) }.getOrDefault(false) }
            } else {
                !enqueued
            }
            settled = true
            return CtrlForwardResult.Failed(failure.message ?: failure::class.simpleName.orEmpty(), claimed = !retracted)
        } finally {
            sub.waiters.remove(reqId, wakeup)
            wakeup.close()
            if (enqueued && !settled) {
                withContext(NonCancellable) {
                    runCatching {
                        withTimeoutOrNull(CtrlCleanupTimeoutMillis) {
                            retractCtrl(targetReplica, reqId)
                        }
                    }
                }
            }
        }
    }

    override suspend fun probe(
        id: EnvironmentId,
        command: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long,
    ): AcpLocalProbeOutcome {
        val owner = channel().boundOwner(id) ?: return AcpLocalProbeOutcome.Disconnected
        val boundedTimeout = timeoutMs.coerceIn(1L, MaxAcpLocalProbeTimeoutMillis)
        val probeId = UUID.randomUUID().toString()
        if (owner.replicaId == replicaId) {
            val live = channel().currentLiveSession(id)?.takeIf { it.owner(replicaId) == owner }
                ?: return AcpLocalProbeOutcome.Disconnected
            return channel().probeAcpLocal(
                live = live,
                probeId = probeId,
                command = command,
                args = args,
                cwd = cwd,
                timeoutMs = boundedTimeout,
            )
        }
        return when (
            val forwarded = forwardCtrl(
                envId = id,
                expectedOwner = owner,
                request = AcpCtrlRequest.Probe(probeId, command, args, cwd, boundedTimeout),
                timeoutMs = boundedTimeout + CtrlReplyGraceMillis,
            )
        ) {
            is CtrlForwardResult.Replied ->
                (forwarded.reply as? AcpCtrlReply.ProbeResult)?.outcome
                    ?: AcpLocalProbeOutcome.Failed("relay", "Unexpected ACP probe reply.", retryable = false)
            is CtrlForwardResult.OwnerChanged -> AcpLocalProbeOutcome.Disconnected
            is CtrlForwardResult.TimedOut -> AcpLocalProbeOutcome.TimedOut
            is CtrlForwardResult.Failed -> AcpLocalProbeOutcome.Failed("relay", forwarded.message, retryable = false)
        }
    }

    override fun localCallClient(): AcpLocalCallClient = LocalCallClientImpl()

    internal fun preparationAdmission(): RedisAcpPreparationAdmission =
        RedisAcpPreparationAdmission(redis, owners, prefix, turns, replicaId)

    @Serializable
    internal data class AcpPreparationReply(val receipt: AcpPreparationReceipt)

    /** Admits one relayed ACP preparation pin using its recorded caller and exact owner lease. */
    public suspend fun admitLocalPreparation(
        live: LiveAgentSession,
        key: String,
        payload: String,
        ttlMillis: Long,
    ): String {
        val unknown = Json.encodeToString(AcpPreparationReply(AcpPreparationReceipt.Unknown))
        val pin = try {
            Json.decodeFromString<AcpPreparationPin>(payload)
        } catch (_: SerializationException) {
            return unknown
        } catch (_: IllegalArgumentException) {
            return unknown
        }
        val owner = live.owner(replicaId)
        if (pin.call.environmentId != live.environmentId || pin.call.generation != live.generation || ttlMillis <= 0L) {
            return unknown
        }
        val pendingKey = "$prefix:call:${pin.call.agentId.value}"
        val values = redis.connectStrings().async()
            .hmget(pendingKey, "command", "lease", "caller", "pin", "call")
            .awaitRedisCancellable()
            .orEmpty()
        val storedCommand = values.getOrNull(0)?.takeIf { it.hasValue() }?.value
        val storedLease = values.getOrNull(1)?.takeIf { it.hasValue() }?.value
        val storedCaller = values.getOrNull(2)?.takeIf { it.hasValue() }?.value
        val storedPin = values.getOrNull(3)?.takeIf { it.hasValue() }?.value
        val storedCall = values.getOrNull(4)?.takeIf { it.hasValue() }?.value
        val expectedCall = Json.encodeToString(AcpCallIdentity.serializer(), pin.call)
        if (storedCommand != key || storedLease != Json.encodeToString(owner) ||
            storedCaller == null || storedPin != payload || storedCall != expectedCall
        ) {
            return unknown
        }
        val caller = try {
            Json.decodeFromString<UserContext>(storedCaller)
        } catch (_: SerializationException) {
            return unknown
        } catch (_: IllegalArgumentException) {
            return unknown
        }
        val receipt = withContext(userContextElement(caller)) {
            preparationAdmission().admitClaimed(key, owner, pin, ttlMillis)
        }
        return Json.encodeToString(AcpPreparationReply(receipt))
    }

    /**
     * Checks registered local ACP calls on this WS owner during the cancel monitor loop
     * without queuing behind the normal 8-slot FIFO.
     */
    public suspend fun onMonitorTick(live: LiveAgentSession) {
        val nowNanos = System.nanoTime()
        for ((stageKey, stageEntry) in remoteStageDeadlines.entries.toList()) {
            if (stageEntry.live !== live) continue
            if (nowNanos >= stageEntry.deadlineNanos || live.isClosed) {
                if (remoteStageDeadlines.remove(stageKey, stageEntry)) {
                    channel().abortAcpStage(
                        live, stageEntry.binding.call, stageEntry.binding.attachmentGeneration, stageKey.stageId,
                    )
                }
            }
        }
        val owner = live.owner(replicaId)
        val snapshot = activeLocalRelays.entries.toList()
        if (snapshot.isEmpty()) return
        val ownerMatches = owners.current(live.environmentId) == owner
        for ((callId, entry) in snapshot) {
            if (live.isClosed) return
            val (binding, job) = entry
            if (binding.call.environmentId != live.environmentId || binding.call.generation != live.generation) continue
            if (!job.isActive) {
                activeLocalRelays.remove(callId, entry)
                continue
            }
            if (!ownerMatches) {
                job.cancel()
                activeLocalRelays.remove(callId, entry)
                continue
            }
            val stillValid = checkMonitorOnRedis(owner, binding)
            if (!stillValid) {
                sealCallLedger(binding.call, binding.attachmentGeneration)
                channel().releaseAcpLocal(live, binding.call, binding.attachmentGeneration, retireAfterUse = true)
                job.cancel()
                activeLocalRelays.remove(callId, entry)
            }
        }
    }

    /** Reconciles a Watchdog-sealed Turn's pending Redis call ledger without touching any successor. */
    public suspend fun reconcileWatchdogSettled(agentId: AgentId, expiredTurnLeaseId: String?): Boolean {
        if (expiredTurnLeaseId.isNullOrBlank()) return false
        val pendingKey = "$prefix:call:${agentId.value}"
        val rawPin = redis.connectStrings().async().hget(pendingKey, "pin").awaitRedisCancellable() ?: return false
        val pin = try {
            Json.decodeFromString<AcpPreparationPin>(rawPin)
        } catch (_: SerializationException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (pin.call.turnLeaseId != expiredTurnLeaseId) return false
        sealCallLedger(pin.call, pin.expected?.attachmentGeneration)
        isolateOriginalAttachment(pin.call, pin.expected?.attachmentGeneration)
        return clearSettledCallInternal(pin.call, requireTurnClosed = true)
    }

    /**
     * Synchronously registers the local call handle and creates the in-memory channel or bounded
     * cross-replica Redis event stream BEFORE returning, then launches the forwarding pump.
     */
    internal suspend fun startLocalCallEventRelay(
        live: LiveAgentSession,
        binding: AcpCallBinding,
        sameReplica: Boolean,
        ttlMillis: Long = EventStreamLease.inWholeMilliseconds,
    ): Job? {
        val events = channel().registerAcpLocalCall(live, binding) ?: return null
        val owner = live.owner(replicaId)
        val memory = if (sameReplica) {
            Channel<EnvironmentControlFrame.AcpLocalEventChunk>(AcpStreamCreditWindowChunks).also {
                if (sameReplicaEventStreams.putIfAbsent(binding.call.callId, it) != null) {
                    it.close()
                    return null
                }
            }
        } else {
            null
        }
        if (!sameReplica && !eventStreams.create(owner, binding, ttlMillis)) {
            channel().unregisterAcpLocalCall(live, binding.call.callId, binding.attachmentGeneration)
            return null
        }
        val relayHolder = java.util.concurrent.atomic.AtomicReference<Pair<AcpCallBinding, Job>?>(null)
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val self = checkNotNull(currentCoroutineContext()[Job])
            val relayEntry = binding to self
            if (activeLocalRelays.putIfAbsent(binding.call.callId, relayEntry) != null) {
                if (memory != null) {
                    memory.close()
                    sameReplicaEventStreams.remove(binding.call.callId, memory)
                }
                return@launch
            }
            relayHolder.set(relayEntry)
            var terminalSent = false
            try {
                if (memory != null) {
                    try {
                        for (chunk in events) {
                            memory.send(chunk)
                            if (chunk.terminal && chunk.isLastChunk) {
                                terminalSent = true
                                break
                            }
                        }
                    } finally {
                        memory.close()
                        sameReplicaEventStreams.remove(binding.call.callId, memory)
                    }
                    return@launch
                }
                var lastForwardedAck = 0L
                val ackPump = launch {
                    eventStreams.withAckSubscription(binding) { signals ->
                        while (!live.isClosed) {
                            val state = eventStreams.readAckAndRenew(owner, binding, ttlMillis)
                            if (state.gone) break
                            if (state.ackedChunks > lastForwardedAck) {
                                lastForwardedAck = state.ackedChunks
                                channel().sendAcpLocalEventAck(live, binding.call, binding.attachmentGeneration, lastForwardedAck)
                            }
                            withTimeoutOrNull(1.seconds) { signals.receiveCatching() }
                        }
                    }
                }
                try {
                    for (chunk in events) {
                        while (!live.isClosed) {
                            when (eventStreams.append(owner, binding, chunk, ttlMillis)) {
                                RedisAcpEventStream.AppendResult.Ok,
                                RedisAcpEventStream.AppendResult.Duplicate,
                                -> break
                                RedisAcpEventStream.AppendResult.Full -> {
                                    delay(25L)
                                    val ack = eventStreams.readAckAndRenew(owner, binding, ttlMillis)
                                    if (ack.gone) return@launch
                                    if (ack.ackedChunks > lastForwardedAck) {
                                        lastForwardedAck = ack.ackedChunks
                                        channel().sendAcpLocalEventAck(live, binding.call, binding.attachmentGeneration, lastForwardedAck)
                                    }
                                }
                                RedisAcpEventStream.AppendResult.Gap,
                                RedisAcpEventStream.AppendResult.Closed,
                                -> return@launch
                            }
                        }
                        if (chunk.terminal && chunk.isLastChunk) {
                            terminalSent = true
                            break
                        }
                    }
                } finally {
                    withContext(NonCancellable) { ackPump.cancel() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                withContext(NonCancellable) {
                    if (!terminalSent && !sameReplica) {
                        runCatching { eventStreams.cleanup(owner, binding) }
                    }
                    relayHolder.get()?.let { activeLocalRelays.remove(binding.call.callId, it) }
                    channel().unregisterAcpLocalCall(live, binding.call.callId, binding.attachmentGeneration)
                }
            }
        }
        if (relayHolder.get() == null) {
            if (memory != null) {
                memory.close()
                sameReplicaEventStreams.remove(binding.call.callId, memory)
            } else {
                eventStreams.cleanup(owner, binding)
            }
            return null
        }
        return job
    }

    private suspend fun matchingRawBridgeOwner(call: AcpCallIdentity): String? {
        val raw = rawOwner(call.agentId) ?: return null
        return matchingBridgeOwnerRaw(raw, call)
    }

    private suspend fun verifyTurnMatchesPinOnRedis(call: AcpCallIdentity): Boolean {
        if (call.turnLeaseId.startsWith(ParkedStopLeasePrefix)) return false
        val agent = call.agentId.value.toString()
        return redis.connectStrings().evalLuaScript<String, String, String>(
            verifyTurnPinCommand,
            ScriptOutputType.VALUE,
            arrayOf(
                "$turns:{$agent}:turn",
                "$turns:watchdog:active_turns",
                "$turns:{$agent}:controls",
            ),
            arrayOf(
                agent,
                call.turnLeaseId,
                call.pin.revertClock.toString(),
                call.pin.turnClock.toString(),
                call.pin.compactCommandId.orEmpty(),
            ),
        ) == "ok"
    }

    private suspend fun callLedgerOp(
        op: String,
        owner: EnvironmentOwner?,
        rawProcess: String?,
        binding: AcpCallBinding?,
        call: AcpCallIdentity,
        payload: String = "",
        extra: String = "",
        extra2: String = "",
        remainingTimeoutMs: Long = 0L,
        allowCancelling: Boolean = false,
    ): String? {
        val agent = call.agentId.value.toString()
        return redis.connectStrings().evalLuaScript<String, String, String>(
            callLedgerCommand,
            ScriptOutputType.VALUE,
            arrayOf(
                owners.key(call.environmentId),
                ownerKey(call.agentId),
                "$turns:{$agent}:turn",
                "$turns:watchdog:active_turns",
                "$turns:{$agent}:controls",
                "$prefix:call:$agent",
            ),
            arrayOf(
                op,
                owner?.let { Json.encodeToString(it) }.orEmpty(),
                rawProcess.orEmpty(),
                call.turnLeaseId,
                Json.encodeToString(AcpCallIdentity.serializer(), call),
                binding?.attachmentGeneration?.toString().orEmpty(),
                binding?.externalSessionId.orEmpty(),
                call.pin.revertClock.toString(),
                call.pin.turnClock.toString(),
                call.pin.compactCommandId.orEmpty(),
                payload,
                extra,
                extra2,
                remainingTimeoutMs.toString(),
                if (allowCancelling) "1" else "0",
            ),
        )
    }

    private suspend fun isStageAllowedOnRedis(owner: EnvironmentOwner, binding: AcpCallBinding): Boolean {
        if (binding.call.pin.compactCommandId != null) return false
        val rawProcess = matchingRawBridgeOwner(binding.call) ?: return false
        return callLedgerOp(
            op = "stage_allowed",
            owner = owner,
            rawProcess = rawProcess,
            binding = binding,
            call = binding.call,
        ) == "ok"
    }

    private suspend fun checkMonitorOnRedis(owner: EnvironmentOwner, binding: AcpCallBinding): Boolean {
        val rawProcess = matchingRawBridgeOwner(binding.call) ?: return false
        return callLedgerOp(
            op = "check_monitor",
            owner = owner,
            rawProcess = rawProcess,
            binding = binding,
            call = binding.call,
            allowCancelling = true,
        ) == "ok"
    }

    private suspend fun admitStepOnRedis(
        owner: EnvironmentOwner,
        binding: AcpCallBinding,
        step: AcpWriteStep,
        remainingTimeoutMs: Long,
    ): Boolean {
        if (remainingTimeoutMs !in 1L..MaxAcpLocalOperationTimeoutMillis) return false
        if (!step.matchesPurpose(binding.call.pin)) return false
        val rawProcess = matchingRawBridgeOwner(binding.call) ?: return false
        return callLedgerOp(
            op = "admit_step",
            owner = owner,
            rawProcess = rawProcess,
            binding = binding,
            call = binding.call,
            payload = step.index.toString(),
            extra = step.kind.name,
            extra2 = step.contentSha256,
            remainingTimeoutMs = remainingTimeoutMs,
        ) == "ok"
    }

    private suspend fun sealCallLedger(call: AcpCallIdentity, attachmentGeneration: Long?) {
        callLedgerOp(
            op = "seal_call",
            owner = null,
            rawProcess = null,
            binding = null,
            call = call,
            payload = attachmentGeneration?.takeIf { it > 0L }?.toString().orEmpty(),
            allowCancelling = true,
        )
    }

    private suspend fun retireMatchingBridge(call: AcpCallIdentity) {
        val raw = matchingRawBridgeOwner(call) ?: return
        val owner = try {
            Json.decodeFromString<BridgeOwner>(raw)
        } catch (_: SerializationException) {
            return
        }
        val result = command(
            ownerKey(call.agentId),
            owner.envId,
            "retire",
            raw,
            "",
            "ACP bridge retired for call=${call.callId.value}",
            call.agentId,
            expected = "",
        )
        if (result == "retiring") {
            revokeStoredCredential(call.agentId)
            signalTermination(call.agentId, owner)
        }
    }

    private suspend fun isolateOriginalAttachment(call: AcpCallIdentity, attachmentGeneration: Long?) {
        val owner = owners.current(call.environmentId)?.takeIf { it.generation == call.generation }
        if (owner != null) {
            if (owner.replicaId == replicaId) {
                val live = channel().currentLiveSession(call.environmentId)?.takeIf { it.owner(replicaId) == owner }
                if (live != null) {
                    channel().releaseAcpLocal(live, call, attachmentGeneration, retireAfterUse = true)
                }
            } else {
                forwardCtrl(
                    envId = call.environmentId,
                    expectedOwner = owner,
                    request = AcpCtrlRequest.Release(call, attachmentGeneration, retireAfterUse = true),
                    timeoutMs = CtrlCleanupTimeoutMillis,
                    caller = currentUserOrNull(),
                )
            }
        }
        retireMatchingBridge(call)
    }

    private suspend fun clearSettledCallInternal(call: AcpCallIdentity, requireTurnClosed: Boolean = false): Boolean {
        val cleared = callLedgerOp(
            op = "clear_settled",
            owner = null,
            rawProcess = null,
            binding = null,
            call = call,
            extra = if (requireTurnClosed) "1" else "0",
            allowCancelling = true,
        ) == "ok"
        if (cleared) {
            sameReplicaEventStreams.remove(call.callId)?.close()
            crossReplicaEntryIds.remove(call.callId)
            activeLocalRelays.remove(call.callId)?.second?.cancel()
            remoteStageDeadlines.keys.removeIf { it.callId == call.callId }
            eventStreams.cleanup(
                owner = null,
                binding = AcpCallBinding(call, attachmentGeneration = 1L, externalSessionId = "cleanup"),
                matchAnyAttachment = true,
            )
        }
        return cleared
    }

    private fun launchHash(target: AcpLocalTarget): String =
        AcpLaunchKey(target.call.environmentId.value, target.command, target.args).projectionHash()

    private fun preparationHash(target: AcpLocalTarget, mode: AcpLocalAcquireMode): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(target.command.encodeToByteArray())
        digest.update(0)
        for (arg in target.args) {
            digest.update(arg.encodeToByteArray())
            digest.update(0)
        }
        digest.update((target.systemPromptAppend ?: "").encodeToByteArray())
        digest.update(0)
        val extId = when (mode) {
            is AcpLocalAcquireMode.Reuse -> "reuse:${mode.attachmentGeneration}:${mode.externalSessionId}"
            is AcpLocalAcquireMode.Open -> {
                val historyHash = mode.newSessionHistory?.let { acpSha256Hex(it.encodeToByteArray()) }.orEmpty()
                "open:${mode.externalSessionId.orEmpty()}:$historyHash"
            }
        }
        digest.update(extId.encodeToByteArray())
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun isAdmittedPreparationState(state: String?): Boolean? {
        if (state == null) return false
        if (state == "running") return true
        if (!state.startsWith('{')) return null
        val reply = runCatching { Json.decodeFromString<AcpPreparationReply>(state) }.getOrNull() ?: return false
        return reply.receipt == AcpPreparationReceipt.First || reply.receipt == AcpPreparationReceipt.Running
    }

    private suspend fun ensurePreparationRegistered(
        owner: EnvironmentOwner,
        target: AcpLocalTarget,
        mode: AcpLocalAcquireMode,
        binding: AcpCallBinding,
    ): Boolean {
        val ttlMillis = EventStreamLease.inWholeMilliseconds
        val commands = channel().commands as? RedisEnvironmentCommandStore ?: return false
        // Initial `attach` has already published the actual binding before admission runs.
        val pin = AcpPreparationPin(
            call = target.call,
            expected = binding,
            launchHash = launchHash(target),
            preparationHash = preparationHash(target, mode),
        )
        val admission = preparationAdmission()
        return admission.withNewPreparation(commands, owner, ttlMillis, target.call.callId, { pin }) { key, _, receipt, wakeups ->
            if (receipt != AcpPreparationReceipt.Reserved) return@withNewPreparation false
            val submitted = admission.submitReserved(key, owner, pin, ttlMillis)
            if (submitted != AcpPreparationReceipt.Enqueued) return@withNewPreparation false
            val route = commands.route(target.call.environmentId, owner, ttlMillis)
            val isOwnerReplica = owner.replicaId == replicaId
            repeat(30) {
                val state = redis.connectStrings().async().get(key).awaitRedisCancellable()
                isAdmittedPreparationState(state)?.let { return@withNewPreparation it }
                if (isOwnerReplica) {
                    if (state == "claimed") {
                        val admitted = admission.admitClaimed(key, owner, pin, ttlMillis)
                        return@withNewPreparation admitted == AcpPreparationReceipt.First || admitted == AcpPreparationReceipt.Running
                    }
                    val peeked = route.peek()
                    if (peeked is CommandPeek.Head && peeked.key == key) {
                        val claimed = route.claim(key, peeked.entryId)
                        if (claimed is CommandClaim.Claimed) {
                            val admitted = admission.admitClaimed(key, owner, pin, ttlMillis)
                            return@withNewPreparation admitted == AcpPreparationReceipt.First || admitted == AcpPreparationReceipt.Running
                        }
                    }
                }
                withTimeoutOrNull(100L) { wakeups.receiveCatching() }
            }
            val finalState = redis.connectStrings().async().get(key).awaitRedisCancellable()
            isAdmittedPreparationState(finalState)?.let { return@withNewPreparation it }
            if (!isOwnerReplica) return@withNewPreparation false
            val finalAdmitted = admission.admitClaimed(key, owner, pin, ttlMillis)
            finalAdmitted == AcpPreparationReceipt.First || finalAdmitted == AcpPreparationReceipt.Running
        }
    }

    private suspend fun acquireLocalOnOwner(
        envOwner: EnvironmentOwner,
        live: LiveAgentSession,
        target: AcpLocalTarget,
        mode: AcpLocalAcquireMode,
    ): AcpLocalAcquireOutcome {
        val call = target.call
        val activeTurn = currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == call.agentId }
            ?: return AcpLocalAcquireOutcome.Stale
        if (activeTurn.lease.value != call.turnLeaseId || call.turnLeaseId.startsWith(ParkedStopLeasePrefix)) {
            return AcpLocalAcquireOutcome.Stale
        }
        if (!verifyTurnMatchesPinOnRedis(call)) return AcpLocalAcquireOutcome.Stale
        if (!listening.get()) bind(turns)

        if (mode is AcpLocalAcquireMode.Reuse) {
            val outcome = channel().acquireAcpLocal(live, target, mode)
            if (outcome is AcpLocalAcquireOutcome.Acquired) {
                val configRev = maxOf(1L, outcome.configRev)
                val projection = AcpConfigProjection(
                    launchHash = launchHash(target),
                    clientConfigId = call.clientId,
                    cwd = call.cwd,
                    externalSessionId = outcome.binding.externalSessionId,
                    options = outcome.configOptions,
                )
                publishAttachmentLocal(
                    AcpProjectionWrite(
                        bridgeId = call.bridgeId,
                        attachment = LiveAcpAttachment(
                            call.agentId, call.invocationId, call.environmentId.value,
                            call.generation.value, outcome.binding.attachmentGeneration,
                        ),
                        expectedAttachment = mode.attachmentGeneration,
                        configRev = configRev,
                        config = projection,
                    ),
                    envOwner,
                )
                if (!ensurePreparationRegistered(envOwner, target, mode, outcome.binding)) {
                    channel().releaseAcpLocal(live, call, outcome.binding.attachmentGeneration, retireAfterUse = false)
                    return AcpLocalAcquireOutcome.Stale
                }
            }
            return outcome
        }

        val openMode = mode as AcpLocalAcquireMode.Open
        val key = ownerKey(call.agentId)
        val envJson = Json.encodeToString(envOwner)
        val bridgeOwner = BridgeOwner(call.bridgeId, replicaId, call.invocationId, call.environmentId, call.generation.value)
        val ownerJson = Json.encodeToString(bridgeOwner)
        val previous = rawOwner(call.agentId).orEmpty()

        // Refuse to spawn a replacement in the same generation until the predecessor reports Terminated.
        val createdState = bus.withSubscription("$key:changes", capacity = 1) { signals ->
            val result = command(key, call.environmentId, "create", ownerJson, envJson, call.turnLeaseId, call.agentId, expected = previous)
            if (result == "retiring") {
                runCatching { Json.decodeFromString<BridgeOwner>(previous) }.getOrNull()
                    ?.let { signalTermination(call.agentId, it) }
                withTimeoutOrNull(RetireWaitTimeout) { signals.receive() }
                command(key, call.environmentId, "create", ownerJson, envJson, call.turnLeaseId, call.agentId, expected = rawOwner(call.agentId).orEmpty())
            } else {
                result
            }
        }
        if (createdState != "opening") {
            return if (createdState == "retiring") AcpLocalAcquireOutcome.Busy else AcpLocalAcquireOutcome.Stale
        }

        var credentialId: String? = null
        var delivered = false
        try {
            val url = backendUrlProvider().trim()
            check(url.isNotEmpty()) { "The ACP backend URL is not available." }
            val ttlMs = openMode.credentialTtlMillis.coerceIn(1L, MaxAcpCredentialTtlMillis)
            val credential = agentCliRegistry.issue(
                AgentCliHostKey(call.agentId, call.invocationId, call.environmentId, call.generation),
                ttl = ttlMs.milliseconds,
            ).also { credentialId = it.credentialId }
            // Store only the opaque credential ID in Redis so any replica can revoke on retirement.
            command(key, call.environmentId, "set_cred", ownerJson, envJson, credential.credentialId, call.agentId)
            val envMap = mapOf(
                "KODEX_AGENT_ID" to call.agentId.value.toString(),
                KodexInvocationIdEnvironmentVariable to call.invocationId,
                "KODEX_BACKEND_URL" to url,
                "KODEX_BACKEND_TOKEN" to credential.plaintextToken,
            )
            val enrichedOpen = openMode.copy(credentialTtlMillis = ttlMs, environment = envMap)
            val outcome = channel().acquireAcpLocal(live, target, enrichedOpen)
            if (outcome !is AcpLocalAcquireOutcome.Acquired) {
                return outcome
            }
            if (command(key, call.environmentId, "ready", ownerJson, envJson, "", call.agentId) != "ready") {
                channel().releaseAcpLocal(live, call, outcome.binding.attachmentGeneration, retireAfterUse = true)
                return AcpLocalAcquireOutcome.Stale
            }
            val configRev = maxOf(1L, outcome.configRev)
            val projection = AcpConfigProjection(
                launchHash = launchHash(target),
                clientConfigId = call.clientId,
                cwd = call.cwd,
                externalSessionId = outcome.binding.externalSessionId,
                options = outcome.configOptions,
            )
            val attached = command(
                key, call.environmentId, "attach", ownerJson, envJson,
                outcome.binding.attachmentGeneration.toString(), call.agentId,
                expected = "", revision = configRev.toString(), config = Json.encodeToString(projection),
            ) == "ok"
            if (!attached || !ensurePreparationRegistered(envOwner, target, enrichedOpen.copy(environment = emptyMap()), outcome.binding)) {
                channel().releaseAcpLocal(live, call, outcome.binding.attachmentGeneration, retireAfterUse = true)
                return AcpLocalAcquireOutcome.Stale
            }
            delivered = true
            return outcome
        } finally {
            if (!delivered) {
                withContext(NonCancellable) {
                    cleanup(call.bridgeId) {
                        command(key, call.environmentId, "close", ownerJson, envJson, "ACP local acquire failed", call.agentId)
                    }
                    cleanup(call.bridgeId) { requestTermination(call.agentId) }
                    credentialId?.let { issued ->
                        cleanup(call.bridgeId) { agentCliRegistry.revokeByCredentialId(issued) }
                    }
                }
            }
        }
    }

    private suspend fun authorizePromptOnOwner(
        owner: EnvironmentOwner,
        live: LiveAgentSession,
        binding: AcpCallBinding,
        stageId: String,
        step: AcpWriteStep,
        writeTimeoutMs: Long,
        sameReplica: Boolean,
    ): Boolean {
        if (stageId.isBlank() || step.kind == AcpWriteKind.Configure || !step.matchesPurpose(binding.call.pin)) {
            return false
        }
        if (step.kind == AcpWriteKind.Compact && step.contentSha256 != acpCompactWriteStepSha256(binding.externalSessionId)) {
            return false
        }
        if (writeTimeoutMs <= 0L) return false
        val boundedTimeoutMs = minOf(writeTimeoutMs, MaxAcpLocalOperationTimeoutMillis)
        val relay = startLocalCallEventRelay(live, binding, sameReplica = sameReplica) ?: return false
        val formalAdmission = AcpFormalWriteAdmission { _, admitBinding, admitStep, remainingTimeoutMs ->
            admitStepOnRedis(owner, admitBinding, admitStep, remainingTimeoutMs)
        }
        val ok = try {
            channel().authorizeAcpPrompt(live, binding, stageId, step, boundedTimeoutMs, formalAdmission)
        } catch (failure: Throwable) {
            relay.cancel()
            throw failure
        }
        if (!ok) {
            relay.cancel()
            withContext(NonCancellable) {
                if (!sameReplica) runCatching { eventStreams.cleanup(owner, binding) }
                channel().unregisterAcpLocalCall(live, binding.call.callId, binding.attachmentGeneration)
            }
        }
        return ok
    }

    private suspend fun cancelPromptOnOwner(
        owner: EnvironmentOwner,
        live: LiveAgentSession,
        binding: AcpCallBinding,
        cancelSeq: Int,
        cancelUnfencedConfirmed: Boolean,
        allowCancellingPhase: Boolean,
    ): AcpLocalCancelStatus {
        if (cancelSeq < 1) return AcpLocalCancelStatus.Stale
        val rawProcess = matchingRawBridgeOwner(binding.call) ?: return AcpLocalCancelStatus.Stale
        val recorded = callLedgerOp(
            op = "record_cancel",
            owner = owner,
            rawProcess = rawProcess,
            binding = binding,
            call = binding.call,
            payload = cancelSeq.toString(),
            extra = if (cancelUnfencedConfirmed) "1" else "0",
            allowCancelling = allowCancellingPhase,
        )
        when (recorded) {
            "ok" -> Unit
            "needs_fence" -> return AcpLocalCancelStatus.RejectedNeedsFence
            "dup" -> return AcpLocalCancelStatus.IgnoredDuplicate
            else -> return AcpLocalCancelStatus.Stale
        }
        val status = channel().cancelAcpPrompt(live, binding, cancelSeq, cancelUnfencedConfirmed)
        if (status == AcpLocalCancelStatus.IgnoredNotReady) {
            callLedgerOp(
                op = "revert_cancel_not_ready",
                owner = null,
                rawProcess = null,
                binding = binding,
                call = binding.call,
                payload = cancelSeq.toString(),
                allowCancelling = true,
            )
        }
        return status
    }

    private suspend fun writeConfigOnOwner(
        owner: EnvironmentOwner,
        live: LiveAgentSession,
        binding: AcpCallBinding,
        opId: String,
        configId: String,
        value: String,
        step: AcpWriteStep,
        timeoutMs: Long,
    ): AcpLocalConfigOutcome {
        if (opId.isBlank() || configId.isBlank() || step.kind != AcpWriteKind.Configure ||
            !step.matchesPurpose(binding.call.pin)
        ) {
            return AcpLocalConfigOutcome.Rejected("invalid_step", "ACP config write step or target is invalid.", retryable = false)
        }
        if (step.contentSha256 != acpConfigWriteStepSha256(binding.externalSessionId, configId, value)) {
            return AcpLocalConfigOutcome.Rejected("digest_mismatch", "ACP config write digest does not match step.", retryable = false)
        }
        if (timeoutMs <= 0L) {
            return AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before send.", retryable = false)
        }
        val boundedTimeoutMs = minOf(timeoutMs, MaxAcpLocalOperationTimeoutMillis)
        val formalAdmission = AcpFormalWriteAdmission { _, admitBinding, admitStep, remainingTimeoutMs ->
            admitStepOnRedis(owner, admitBinding, admitStep, remainingTimeoutMs)
        }
        return channel().writeAcpConfig(live, binding, opId, configId, value, step, boundedTimeoutMs, formalAdmission)
    }

    private inner class LocalCallClientImpl : AcpLocalCallClient {
        private suspend fun requireBoundOwner(call: AcpCallIdentity): EnvironmentOwner? {
            val owner = channel().boundOwner(call.environmentId) ?: return null
            return owner.takeIf { it.generation == call.generation }
        }

        private fun localLive(call: AcpCallIdentity, owner: EnvironmentOwner): LiveAgentSession? =
            channel().currentLiveSession(call.environmentId)?.takeIf { it.owner(replicaId) == owner }

        override suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome {
            val call = target.call
            val envOwner = requireBoundOwner(call) ?: return AcpLocalAcquireOutcome.Disconnected
            val activeTurn = currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == call.agentId }
                ?: return AcpLocalAcquireOutcome.Stale
            if (activeTurn.lease.value != call.turnLeaseId || call.turnLeaseId.startsWith(ParkedStopLeasePrefix)) {
                return AcpLocalAcquireOutcome.Stale
            }
            if (envOwner.replicaId == replicaId) {
                val live = localLive(call, envOwner) ?: return AcpLocalAcquireOutcome.Disconnected
                return acquireLocalOnOwner(envOwner, live, target, mode)
            }
            // Plaintext CLI tokens are strictly issued by the WS owner and never cross Redis.
            val sanitizedMode = if (mode is AcpLocalAcquireMode.Open) mode.copy(environment = emptyMap()) else mode
            val forwarded = try {
                forwardCtrl(
                    envId = call.environmentId,
                    expectedOwner = envOwner,
                    request = AcpCtrlRequest.Acquire(target, sanitizedMode),
                    timeoutMs = CtrlAcquireTimeoutMillis,
                )
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        withTimeoutOrNull(CtrlCleanupTimeoutMillis) {
                            release(call, attachmentGeneration = null, retireAfterUse = mode is AcpLocalAcquireMode.Open)
                        }
                    }
                }
                throw cancelled
            }
            return when (forwarded) {
                is CtrlForwardResult.Replied ->
                    (forwarded.reply as? AcpCtrlReply.AcquireResult)?.outcome
                        ?: AcpLocalAcquireOutcome.Failed("relay", "Unexpected ACP acquire reply.", retryable = false)
                is CtrlForwardResult.OwnerChanged -> {
                    logger.warn { "ACP acquire failed (${forwarded.stage}) for env=${call.environmentId.value} claimed=${forwarded.claimed}" }
                    AcpLocalAcquireOutcome.Disconnected
                }
                is CtrlForwardResult.TimedOut -> {
                    if (forwarded.claimed) {
                        withContext(NonCancellable) {
                            runCatching {
                                withTimeoutOrNull(CtrlCleanupTimeoutMillis) {
                                    release(call, attachmentGeneration = null, retireAfterUse = mode is AcpLocalAcquireMode.Open)
                                }
                            }
                        }
                    }
                    AcpLocalAcquireOutcome.Failed(
                        "relay_timeout",
                        "Timed out waiting for WS owner replica '${forwarded.targetReplicaId}' to complete ACP acquire.",
                        retryable = true,
                    )
                }
                is CtrlForwardResult.Failed ->
                    AcpLocalAcquireOutcome.Failed("relay", forwarded.message, retryable = false)
            }
        }

        override suspend fun stagePrompt(
            binding: AcpCallBinding,
            stageId: String,
            payloadBytes: ByteArray,
        ): AcpLocalStageOutcome {
            if (binding.call.pin.compactCommandId != null) {
                return AcpLocalStageOutcome.Rejected(
                    stageId, "purpose_mismatch", "Native /compact call must not stage prompt parts.", retryable = false,
                )
            }
            val owner = requireBoundOwner(binding.call) ?: return AcpLocalStageOutcome.Stale(stageId)
            val authorized = isStageAllowedOnRedis(owner, binding)
            if (!authorized) return AcpLocalStageOutcome.Stale(stageId)
            if (owner.replicaId == replicaId) {
                val live = localLive(binding.call, owner) ?: return AcpLocalStageOutcome.Stale(stageId)
                return channel().stageAcpPrompt(live, binding, stageId, payloadBytes)
            }
            val chunks = encodeAcpRawChunks(payloadBytes, MaxAcpLocalStagePayloadBytes)
            var seq = 0L
            try {
                for (chunk in chunks) {
                    val currentSeq = ++seq
                    val timeout = if (chunk.isLastChunk) {
                        MaxAcpLocalOperationTimeoutMillis + CtrlReplyGraceMillis
                    } else {
                        CtrlStageChunkTimeoutMillis
                    }
                    val forwarded = forwardCtrl(
                        envId = binding.call.environmentId,
                        expectedOwner = owner,
                        request = AcpCtrlRequest.StageChunk(
                            binding = binding,
                            stageId = stageId,
                            chunkSeq = currentSeq,
                            chunkOffset = chunk.chunkOffset,
                            totalBytes = chunk.totalBytes,
                            isLastChunk = chunk.isLastChunk,
                            payloadBase64 = chunk.payloadBase64,
                        ),
                        timeoutMs = timeout,
                    )
                    when (forwarded) {
                        is CtrlForwardResult.Replied -> when (val reply = forwarded.reply) {
                            AcpCtrlReply.StageChunkAccepted -> {
                                if (chunk.isLastChunk) {
                                    return AcpLocalStageOutcome.Rejected(
                                        stageId, "relay", "WS owner did not return a terminal stage outcome.", retryable = false,
                                    )
                                }
                            }
                            is AcpCtrlReply.StageResult -> return reply.outcome
                            else -> return AcpLocalStageOutcome.Rejected(
                                stageId, "relay", "Unexpected ACP stage reply.", retryable = false,
                            )
                        }
                        is CtrlForwardResult.OwnerChanged -> {
                            logger.warn { "ACP stagePrompt aborted (${forwarded.stage}) at chunk=$currentSeq for env=${binding.call.environmentId.value}" }
                            return AcpLocalStageOutcome.Stale(stageId)
                        }
                        is CtrlForwardResult.TimedOut -> {
                            withContext(NonCancellable) {
                                runCatching { withTimeoutOrNull(CtrlCleanupTimeoutMillis) { abortStage(binding, stageId) } }
                            }
                            return AcpLocalStageOutcome.Rejected(
                                stageId,
                                "relay_timeout",
                                "Timed out staging ACP prompt chunk $currentSeq on WS owner replica '${forwarded.targetReplicaId}'.",
                                retryable = true,
                            )
                        }
                        is CtrlForwardResult.Failed -> {
                            withContext(NonCancellable) {
                                runCatching { withTimeoutOrNull(CtrlCleanupTimeoutMillis) { abortStage(binding, stageId) } }
                            }
                            return AcpLocalStageOutcome.Rejected(stageId, "relay", forwarded.message, retryable = false)
                        }
                    }
                }
                return AcpLocalStageOutcome.Stale(stageId)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    runCatching { withTimeoutOrNull(CtrlCleanupTimeoutMillis) { abortStage(binding, stageId) } }
                }
                throw cancelled
            }
        }

        override suspend fun abortStage(binding: AcpCallBinding, stageId: String) {
            val owner = owners.current(binding.call.environmentId)?.takeIf { it.generation == binding.call.generation }
                ?: return
            if (owner.replicaId == replicaId) {
                val live = localLive(binding.call, owner) ?: return
                channel().abortAcpStage(live, binding.call, binding.attachmentGeneration, stageId)
                return
            }
            val forwarded = forwardCtrl(
                envId = binding.call.environmentId,
                expectedOwner = owner,
                request = AcpCtrlRequest.AbortStage(binding.call, binding.attachmentGeneration, stageId),
                timeoutMs = CtrlCleanupTimeoutMillis,
                caller = currentUserOrNull(),
            )
            if (forwarded !is CtrlForwardResult.Replied) {
                logger.debug { "Best-effort remote ACP abortStage did not confirm for stageId=$stageId: $forwarded" }
            }
        }

        override suspend fun authorizePrompt(
            binding: AcpCallBinding,
            stageId: String,
            step: AcpWriteStep,
            writeTimeoutMs: Long,
        ): Boolean {
            if (stageId.isBlank() || step.kind == AcpWriteKind.Configure || !step.matchesPurpose(binding.call.pin)) {
                return false
            }
            if (step.kind == AcpWriteKind.Compact && step.contentSha256 != acpCompactWriteStepSha256(binding.externalSessionId)) {
                return false
            }
            if (writeTimeoutMs <= 0L) return false
            val boundedTimeout = minOf(writeTimeoutMs, MaxAcpLocalOperationTimeoutMillis)
            val owner = requireBoundOwner(binding.call) ?: return false
            if (owner.replicaId == replicaId) {
                val live = localLive(binding.call, owner) ?: return false
                return authorizePromptOnOwner(owner, live, binding, stageId, step, boundedTimeout, sameReplica = true)
            }
            return when (
                val forwarded = forwardCtrl(
                    envId = binding.call.environmentId,
                    expectedOwner = owner,
                    request = AcpCtrlRequest.AuthorizePrompt(binding, stageId, step, boundedTimeout),
                    timeoutMs = boundedTimeout + CtrlReplyGraceMillis,
                    requestTtlMs = boundedTimeout,
                )
            ) {
                is CtrlForwardResult.Replied ->
                    (forwarded.reply as? AcpCtrlReply.AuthorizeResult)?.authorized == true
                is CtrlForwardResult.OwnerChanged -> {
                    if (!forwarded.claimed) {
                        false
                    } else {
                        throw IllegalStateException(
                            "ACP authorizePrompt outcome unknown (${forwarded.stage}) for call '${binding.call.callId.value}'.",
                        )
                    }
                }
                is CtrlForwardResult.TimedOut -> {
                    if (!forwarded.claimed) {
                        false
                    } else {
                        throw IllegalStateException(
                            "ACP authorizePrompt outcome unknown (relay_timeout on replica '${forwarded.targetReplicaId}') for call '${binding.call.callId.value}'.",
                        )
                    }
                }
                is CtrlForwardResult.Failed -> {
                    if (!forwarded.claimed) {
                        false
                    } else {
                        throw IllegalStateException(
                            "ACP authorizePrompt outcome unknown (relay_error: ${forwarded.message}) for call '${binding.call.callId.value}'.",
                        )
                    }
                }
            }
        }

        override suspend fun cancelPrompt(
            binding: AcpCallBinding,
            cancelSeq: Int,
            cancelUnfencedConfirmed: Boolean,
            allowCancellingPhase: Boolean,
        ): AcpLocalCancelStatus {
            val owner = requireBoundOwner(binding.call) ?: return AcpLocalCancelStatus.Stale
            if (owner.replicaId == replicaId) {
                val live = localLive(binding.call, owner) ?: return AcpLocalCancelStatus.Stale
                return cancelPromptOnOwner(owner, live, binding, cancelSeq, cancelUnfencedConfirmed, allowCancellingPhase)
            }
            return when (
                val forwarded = forwardCtrl(
                    envId = binding.call.environmentId,
                    expectedOwner = owner,
                    request = AcpCtrlRequest.CancelPrompt(binding, cancelSeq, cancelUnfencedConfirmed, allowCancellingPhase),
                    timeoutMs = MaxAcpLocalCancelWriteMillis + CtrlCancelGraceMillis,
                )
            ) {
                is CtrlForwardResult.Replied ->
                    (forwarded.reply as? AcpCtrlReply.CancelResult)?.status ?: AcpLocalCancelStatus.Stale
                is CtrlForwardResult.OwnerChanged -> {
                    logger.warn { "ACP cancelPrompt failed (${forwarded.stage}) for env=${binding.call.environmentId.value} seq=$cancelSeq" }
                    AcpLocalCancelStatus.Stale
                }
                is CtrlForwardResult.TimedOut -> {
                    logger.warn { "ACP cancelPrompt timed out on replica '${forwarded.targetReplicaId}' for env=${binding.call.environmentId.value} seq=$cancelSeq" }
                    AcpLocalCancelStatus.Stale
                }
                is CtrlForwardResult.Failed -> {
                    logger.warn { "ACP cancelPrompt relay failed: ${forwarded.message}" }
                    AcpLocalCancelStatus.Stale
                }
            }
        }

        override suspend fun writeConfig(
            binding: AcpCallBinding,
            opId: String,
            configId: String,
            value: String,
            step: AcpWriteStep,
            timeoutMs: Long,
        ): AcpLocalConfigOutcome {
            if (opId.isBlank() || configId.isBlank() || step.kind != AcpWriteKind.Configure ||
                !step.matchesPurpose(binding.call.pin)
            ) {
                return AcpLocalConfigOutcome.Rejected("invalid_step", "ACP config write step or target is invalid.", retryable = false)
            }
            if (step.contentSha256 != acpConfigWriteStepSha256(binding.externalSessionId, configId, value)) {
                return AcpLocalConfigOutcome.Rejected("digest_mismatch", "ACP config write digest does not match step.", retryable = false)
            }
            if (timeoutMs <= 0L) {
                return AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before send.", retryable = false)
            }
            val owner = requireBoundOwner(binding.call) ?: return AcpLocalConfigOutcome.Disconnected
            val boundedTimeout = minOf(timeoutMs, MaxAcpLocalOperationTimeoutMillis)
            if (owner.replicaId == replicaId) {
                val live = localLive(binding.call, owner) ?: return AcpLocalConfigOutcome.Disconnected
                return writeConfigOnOwner(owner, live, binding, opId, configId, value, step, boundedTimeout)
            }
            return when (
                val forwarded = forwardCtrl(
                    envId = binding.call.environmentId,
                    expectedOwner = owner,
                    request = AcpCtrlRequest.WriteConfig(binding, opId, configId, value, step, boundedTimeout),
                    timeoutMs = boundedTimeout + CtrlReplyGraceMillis,
                    requestTtlMs = boundedTimeout,
                )
            ) {
                is CtrlForwardResult.Replied ->
                    (forwarded.reply as? AcpCtrlReply.ConfigResult)?.outcome
                        ?: AcpLocalConfigOutcome.Rejected("relay", "Unexpected ACP config write reply.", retryable = false)
                is CtrlForwardResult.OwnerChanged -> AcpLocalConfigOutcome.Disconnected
                is CtrlForwardResult.TimedOut -> AcpLocalConfigOutcome.Rejected(
                    "relay_timeout",
                    "Timed out waiting for WS owner replica '${forwarded.targetReplicaId}' to complete ACP config write '$configId'.",
                    retryable = false,
                )
                is CtrlForwardResult.Failed -> AcpLocalConfigOutcome.Rejected("relay", forwarded.message, retryable = false)
            }
        }

        override fun observeEventChunks(binding: AcpCallBinding): Flow<EnvironmentControlFrame.AcpLocalEventChunk> = channelFlow {
            val local = sameReplicaEventStreams[binding.call.callId]
            if (local != null) {
                for (chunk in local) {
                    send(chunk)
                    if (chunk.terminal && chunk.isLastChunk) break
                }
                return@channelFlow
            }
            val pendingIds = ConcurrentSkipListMap<Long, String>()
            crossReplicaEntryIds[binding.call.callId] = pendingIds
            var afterSeq = 0L
            var done = false
            try {
                eventStreams.withNotifySubscription(binding) { signals ->
                    while (!done) {
                        when (val result = eventStreams.read(binding, afterSeq, AcpStreamCreditWindowChunks)) {
                            is RedisAcpEventStream.ReadResult.Chunks -> {
                                for ((entryId, chunk) in result.entries) {
                                    pendingIds[chunk.chunkSeq] = entryId
                                    send(chunk)
                                    afterSeq = maxOf(afterSeq, chunk.chunkSeq)
                                    if (chunk.terminal && chunk.isLastChunk) {
                                        done = true
                                        break
                                    }
                                }
                                if (!done && result.entries.isEmpty()) {
                                    withTimeoutOrNull(1.seconds) { signals.receiveCatching() }
                                }
                            }
                            RedisAcpEventStream.ReadResult.Gap,
                            RedisAcpEventStream.ReadResult.Gone,
                            -> {
                                done = true
                                break
                            }
                        }
                    }
                }
            } finally {
                if (!done || pendingIds.isEmpty()) {
                    crossReplicaEntryIds.remove(binding.call.callId, pendingIds)
                }
            }
        }.buffer(0)

        override suspend fun ackEvents(binding: AcpCallBinding, ackedChunks: Long) {
            if (ackedChunks <= 0L) return
            val live = channel().currentLiveSession(binding.call.environmentId)
            if (live != null && live.generation == binding.call.generation &&
                sameReplicaEventStreams.containsKey(binding.call.callId)
            ) {
                channel().sendAcpLocalEventAck(live, binding.call, binding.attachmentGeneration, ackedChunks)
                return
            }
            val pendingIds = crossReplicaEntryIds[binding.call.callId]
            val entryIds = if (pendingIds == null) {
                emptyList()
            } else {
                buildList {
                    val iterator = pendingIds.headMap(ackedChunks, true).entries.iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        add(entry.value)
                        iterator.remove()
                    }
                }
            }
            eventStreams.ackAndTrim(binding, ackedChunks, entryIds, EventStreamLease.inWholeMilliseconds)
        }

        override suspend fun release(call: AcpCallIdentity, attachmentGeneration: Long?, retireAfterUse: Boolean) {
            sealCallLedger(call, attachmentGeneration)
            val owner = owners.current(call.environmentId)?.takeIf { it.generation == call.generation }
            if (owner != null) {
                if (owner.replicaId == replicaId) {
                    val live = localLive(call, owner)
                    if (live != null) {
                        channel().releaseAcpLocal(live, call, attachmentGeneration, retireAfterUse)
                    }
                } else {
                    val forwarded = forwardCtrl(
                        envId = call.environmentId,
                        expectedOwner = owner,
                        request = AcpCtrlRequest.Release(call, attachmentGeneration, retireAfterUse),
                        timeoutMs = CtrlCleanupTimeoutMillis,
                        caller = currentUserOrNull(),
                    )
                    if (forwarded !is CtrlForwardResult.Replied) {
                        logger.debug { "Best-effort remote ACP release did not confirm for call=${call.callId.value}: $forwarded" }
                    }
                }
            }
            if (retireAfterUse) {
                retireMatchingBridge(call)
            }
        }

        override suspend fun lookupLiveBinding(
            agentId: AgentId,
            envId: String,
            generation: Long,
            clientId: String,
            cwd: String,
            launchHash: String,
            externalSessionId: String?,
            pin: AcpCallPin,
        ): Pair<AcpCallIdentity, AcpCallBinding>? {
            val turn = currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == agentId } ?: return null
            if (turn.lease.value.startsWith(ParkedStopLeasePrefix)) return null
            val environmentId = EnvironmentId(envId)
            val envOwner = owners.current(environmentId)?.takeIf { it.generation.value == generation } ?: return null
            val caller = currentUserOrNull()
            if (caller != null && !envOwner.permits(caller)) return null
            val rawOwnerJson = rawOwner(agentId) ?: return null
            val owner = try {
                Json.decodeFromString<BridgeOwner>(rawOwnerJson)
            } catch (_: SerializationException) {
                return null
            }
            val invocation = owner.invocationId?.takeIf(String::isNotBlank) ?: return null
            if (owner.envId != environmentId || owner.gen != generation) return null
            val agent = agentId.value.toString()
            val verified = redis.connectStrings().evalLuaScript<String, String, List<String>>(
                lookupLiveBindingCommand,
                ScriptOutputType.MULTI,
                arrayOf(
                    owners.key(environmentId),
                    ownerKey(agentId),
                    "$turns:{$agent}:turn",
                    "$turns:watchdog:active_turns",
                    "$turns:{$agent}:controls",
                ),
                arrayOf(
                    Json.encodeToString(envOwner),
                    rawOwnerJson,
                    agent,
                    turn.lease.value,
                    pin.revertClock.toString(),
                    pin.turnClock.toString(),
                    pin.compactCommandId.orEmpty(),
                    clientId,
                    cwd,
                    launchHash,
                    externalSessionId.orEmpty(),
                ),
            ) ?: return null
            val attachmentGen = verified.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val actualExternalSessionId = verified.getOrNull(1)?.takeIf(String::isNotBlank) ?: return null
            if (externalSessionId != null && actualExternalSessionId != externalSessionId) return null
            val call = AcpCallIdentity(
                agentId = agentId,
                turnLeaseId = turn.lease.value,
                callId = ExecutionCallId(UUID.randomUUID().toString()),
                environmentId = environmentId,
                generation = ConnectionGeneration(generation),
                invocationId = invocation,
                bridgeId = owner.bridgeId,
                clientId = clientId,
                cwd = cwd,
                pin = pin,
            )
            return call to AcpCallBinding(call, attachmentGen, actualExternalSessionId)
        }

        override suspend fun clearSettledCall(call: AcpCallIdentity): Boolean = clearSettledCallInternal(call)

        override suspend fun reconcileWatchdogSettled(agentId: AgentId, expiredTurnLeaseId: String?): Boolean =
            this@RedisAcpBridges.reconcileWatchdogSettled(agentId, expiredTurnLeaseId)

        override suspend fun publishConfigProjection(
            binding: AcpCallBinding,
            launchHash: String,
            configRev: Long,
            options: List<AcpConfigOption>,
        ): Boolean {
            if (configRev <= 0L) return false
            val call = binding.call
            return publishAttachment(
                AcpProjectionWrite(
                    bridgeId = call.bridgeId,
                    attachment = LiveAcpAttachment(
                        call.agentId, call.invocationId, call.environmentId.value,
                        call.generation.value, binding.attachmentGeneration,
                    ),
                    expectedAttachment = binding.attachmentGeneration,
                    configRev = configRev,
                    config = AcpConfigProjection(launchHash, call.clientId, call.cwd, binding.externalSessionId, options),
                ),
            )
        }

        override suspend fun probe(
            environmentId: String,
            command: String,
            args: List<String>,
            cwd: String?,
            timeoutMs: Long,
        ): AcpLocalProbeOutcome = this@RedisAcpBridges.probe(
            EnvironmentId(environmentId), command, args, cwd ?: "/tmp", timeoutMs,
        )

        override suspend fun hasLiveProcess(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
            this@RedisAcpBridges.hasLiveBridge(agentId, invocationId, envId, generation)

        override suspend fun captureRetirement(agentId: AgentId): AcpRetirement? =
            captureProcess(agentId)?.action
    }

    private suspend fun cleanup(id: String, action: suspend () -> Unit) {
        try {
            withTimeout(CleanupTimeout) { action() }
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
        if (!credentialProbe) {
            val caller = currentUserOrNull()
            if (caller == null && write == null || caller != null && !environment.permits(caller)) return null
        }
        val op = when {
            write != null -> "attach"
            invocationId == null -> "projection"
            else -> "lookup"
        }
        return command(
            ownerKey(agentId), owner.envId, op, raw, Json.encodeToString(environment),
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

    private suspend fun publishAttachmentLocal(write: AcpProjectionWrite, expectedOwner: EnvironmentOwner? = null): Boolean =
        with(write.attachment) {
            require(write.configRev > 0 && attachmentGeneration > 0)
            if (expectedOwner != null) {
                val raw = rawOwner(agentId) ?: return@with false
                val owner = Json.decodeFromString<BridgeOwner>(raw)
                if (owner.envId.value != environmentId || owner.gen != connectionGeneration ||
                    owner.invocationId != invocationId || owner.bridgeId != write.bridgeId ||
                    owner.workerReplicaId != replicaId
                ) return@with false
                val current = owners.current(owner.envId)?.takeIf { it == expectedOwner } ?: return@with false
                val caller = currentUserOrNull()
                if (caller != null && !current.permits(caller)) return@with false
                return@with command(
                    ownerKey(agentId), owner.envId, "attach", raw, Json.encodeToString(current),
                    attachmentGeneration.toString(), agentId,
                    expected = write.expectedAttachment?.toString().orEmpty(),
                    revision = write.configRev.toString(),
                    config = Json.encodeToString(write.config),
                ) == "ok"
            }
            lookup(agentId, invocationId, environmentId, connectionGeneration, write) == "ok"
        }

    override suspend fun publishAttachment(write: AcpProjectionWrite): Boolean = with(write.attachment) {
        require(write.configRev > 0 && attachmentGeneration > 0)
        val envId = EnvironmentId(environmentId)
        val envOwner = owners.current(envId)?.takeIf { it.generation.value == connectionGeneration } ?: return@with false
        if (envOwner.replicaId == replicaId) {
            return@with publishAttachmentLocal(write, envOwner)
        }
        val caller = currentUserOrNull()
        if (caller != null && !envOwner.permits(caller)) return@with false
        return@with when (
            val forwarded = forwardCtrl(
                envId = envId,
                expectedOwner = envOwner,
                request = AcpCtrlRequest.PublishProjection(
                    bridgeId = write.bridgeId,
                    agentId = agentId,
                    invocationId = invocationId,
                    environmentId = environmentId,
                    connectionGeneration = connectionGeneration,
                    attachmentGeneration = attachmentGeneration,
                    expectedAttachment = write.expectedAttachment,
                    configRev = write.configRev,
                    config = write.config,
                ),
                timeoutMs = CtrlPublishTimeoutMillis,
                caller = caller,
            )
        ) {
            is CtrlForwardResult.Replied -> (forwarded.reply as? AcpCtrlReply.PublishResult)?.published == true
            else -> false
        }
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

    override fun observeVersionedProjection(
        agentId: AgentId,
        environmentId: String,
    ): Flow<AcpVersionedConfigProjection?> = flow {
        val envId = EnvironmentId(environmentId)
        val guard = VersionedProjectionGuard()
        while (currentCoroutineContext().isActive) {
            try {
                val caller = currentUserOrNull()
                if (caller == null || channel().inventory.bindEnvironment(caller, envId) == null) {
                    emit(null)
                    return@flow
                }
                val signals = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                val disconnected = AtomicBoolean(false)
                val disconnectEpoch = AtomicLong(0L)
                bus.withSubscription(
                    channelName = "${ownerKey(agentId)}:changes",
                    onEvent = { event ->
                        if (event is RedisPubSubEvent.Reconnected) {
                            disconnected.set(false)
                        }
                        signals.trySend(Unit)
                    },
                    onClose = { signals.close() },
                    onDisconnected = {
                        disconnected.set(true)
                        disconnectEpoch.incrementAndGet()
                        signals.trySend(Unit)
                    },
                ) {
                    while (currentCoroutineContext().isActive) {
                        if (disconnected.get()) {
                            emit(null)
                        } else {
                            val epochBefore = disconnectEpoch.get()
                            val candidate = lookupVersionedProjection(agentId, environmentId, caller)
                            if (disconnected.get() || disconnectEpoch.get() != epochBefore) {
                                emit(null)
                            } else {
                                emit(guard.acceptOrNull(candidate))
                            }
                        }
                        val received = withTimeoutOrNull(5.seconds) { signals.receiveCatching() }
                        if (received != null && received.isClosed) {
                            throw IllegalStateException("ACP projection subscription closed.")
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                emit(null)
                delay(1.seconds)
            }
        }
    }

    private suspend fun lookupVersionedProjection(
        agentId: AgentId,
        environmentId: String,
        caller: UserContext,
    ): AcpVersionedConfigProjection? {
        repeat(2) {
            val raw = rawOwner(agentId) ?: return null
            val owner = try {
                Json.decodeFromString<BridgeOwner>(raw)
            } catch (_: SerializationException) {
                return null
            }
            if (owner.bridgeId.isBlank() || owner.envId.value != environmentId) return null
            val environment = owners.current(owner.envId)?.takeIf { it.generation.value == owner.gen } ?: return null
            if (!environment.permits(caller)) return null
            val row = redis.connectStrings().evalLuaScript<String, String, List<String>>(
                readVersionedProjectionScript,
                ScriptOutputType.MULTI,
                arrayOf(
                    ownerKey(agentId),
                    owners.key(owner.envId),
                    "$turns:{${agentId.value}}:turn",
                    "$turns:watchdog:active_turns",
                ),
                arrayOf(raw, Json.encodeToString(environment), agentId.value.toString()),
            ).orEmpty()
            if (row.size == 1 && row[0] == VersionedProjectionStaleOwnerMarker) {
                return@repeat
            }
            if (row.size != 3) return null
            val returnedOwnerRaw = row[0]
            val rawConfigRev = row[1]
            val rawConfig = row[2]
            if (returnedOwnerRaw != raw) return null
            val verifiedOwner = try {
                Json.decodeFromString<BridgeOwner>(returnedOwnerRaw)
            } catch (_: SerializationException) {
                return null
            }
            if (verifiedOwner != owner ||
                verifiedOwner.bridgeId.isBlank() ||
                verifiedOwner.envId.value != environmentId
            ) {
                return null
            }
            val configRev = rawConfigRev.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val projection = try {
                Json.decodeFromString<AcpConfigProjection>(rawConfig)
            } catch (_: SerializationException) {
                return null
            }
            return AcpVersionedConfigProjection(
                bridgeId = verifiedOwner.bridgeId,
                configRev = configRev,
                projection = projection,
            )
        }
        return null
    }

    override suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement? {
        val raw = rawOwner(agentId) ?: return null
        val owner = Json.decodeFromString<BridgeOwner>(raw)
        val turn = currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == agentId }
        return AcpProcessRetirement(owner.bridgeId, AcpRetirement {
            val result = command(
                ownerKey(agentId), owner.envId, "retire", raw, "",
                "ACP bridge retired or disconnected: bridgeId=${owner.bridgeId}",
                agentId, expected = turn?.lease?.value.orEmpty(),
            )
            if (result == "retiring") {
                revokeStoredCredential(agentId)
                signalTermination(agentId, owner)
            }
        })
    }

    private suspend fun revokeStoredCredential(agent: AgentId) {
        val credId = redis.connectStrings().async().hget(ownerKey(agent), "credId").awaitRedisCancellable()
            ?.takeIf { it.isNotBlank() } ?: return
        cleanup(credId) { agentCliRegistry.revokeByCredentialId(credId) }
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
            revokeStoredCredential(agent)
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
        revokeStoredCredential(agent)
        command(ownerKey(agent), env, "terminated", raw, Json.encodeToString(target), "", agent)
    }

    private suspend fun command(
        key: String, env: EnvironmentId, op: String, owner: String, environment: String, value: String,
        agent: AgentId?, expected: String = "", revision: String = "", config: String = "",
    ): String = redis.connectStrings().evalLuaScript<String, String, String>(
        bridgeCommand, ScriptOutputType.VALUE,
        arrayOf(key, owners.key(env), "$turns:{${agent?.value}}:turn", "$turns:watchdog:active_turns"),
        arrayOf(op, owner, environment, value, agent?.value?.toString().orEmpty(), expected, revision, config),
    ) ?: error("Missing ACP directory response.")
}

// Compare serialized identities, not Lua numbers: both PG generations and attachment epochs are Long.
private val bridgeCommand = RedisLuaScript(
    """
    local k, env, turn, watchdog = unpack(KEYS)
    local op, owner, lease, value, agent, expected, rev, config = unpack(ARGV)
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
    local function retire(reason)
        if redis.call('HGET', k, 'state') ~= 'retiring' then
            redis.call('HDEL', k, 'attachment', 'config', 'configRev', 'openingTurn')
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
        if agent ~= '' then redis.call('PERSIST', k) end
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
        if state ~= 'retiring' and redis.call('HGET', k, 'lease') ~= lease then return '' end
        redis.call('DEL', k)
        signal()
        return 'terminated'
    end
    if redis.call('HGET', k, 'lease') ~= lease then return '' end
    if state == 'retiring' then
        if op == 'check' then return redis.call('HGET', k, 'closed') end
        return ''
    end
    if op == 'set_cred' then
        if state ~= 'opening' then return '' end
        redis.call('HSET', k, 'credId', value)
        return 'ok'
    end
    local opening = redis.call('HGET', k, 'openingTurn')
    if opening and not authorized(opening) then return '' end
    if op == 'ready' then
        if state ~= 'opening' then return '' end
        redis.call('HSET', k, 'state', 'ready')
        signal()
        return 'ready'
    end
    if op == 'check' then return state end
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

// Atomically read owner, configRev, and config in one Lua evaluation as raw decimal/JSON strings
// (never via Lua tonumber/double) so bridgeId cannot splice across bridges and 64-bit Long configRev
// never loses precision; never returns lease, credId, openingTurn, or attachment.
private val readVersionedProjectionScript = RedisLuaScript(
    """
    local k, env, turn, watchdog = unpack(KEYS)
    local expectedOwner, expectedLease, agent = unpack(ARGV)
    local fields = redis.call('HMGET', k, 'owner', 'env', 'lease', 'state', 'openingTurn', 'attachment', 'configRev', 'config')
    local currentOwner, storedEnv, storedLease, state, opening, attachment, configRev, config =
        fields[1], fields[2], fields[3], fields[4], fields[5], fields[6], fields[7], fields[8]
    if not currentOwner or storedEnv ~= env then return {} end
    if currentOwner ~= expectedOwner then return { '$VersionedProjectionStaleOwnerMarker' } end
    if redis.call('GET', env) ~= expectedLease or storedLease ~= expectedLease then return {} end
    if state ~= 'ready' then return {} end
    if opening then
        if opening == '' then return {} end
        local t = redis.call('TIME')
        local now = t[1] * 1000 + math.floor(t[2] / 1000)
        local rawTurn = redis.call('GET', turn)
        local deadline = redis.call('ZSCORE', watchdog, agent)
        if not rawTurn or not deadline or tonumber(deadline) <= now then return {} end
        local ok, active = pcall(cjson.decode, rawTurn)
        if not ok or type(active) ~= 'table' or active.type ~= 'active' or active.leaseId ~= opening
            or type(active.phase) ~= 'table' or type(active.phase.type) ~= 'string'
            or active.phase.type == 'cancelling' then
            return {}
        end
    end
    local function isPositiveInt64(raw)
        if not raw or raw == '' or not string.match(raw, '^[1-9]%d*$') then return false end
        return #raw < 19 or (#raw == 19 and raw <= '9223372036854775807')
    end
    if not isPositiveInt64(attachment) or not isPositiveInt64(configRev) then return {} end
    if not config or config == '' then return {} end
    return { currentOwner, configRev, config }
    """.trimIndent(),
)

private class VersionedProjectionGuard {
    private var activeBridgeId: String? = null
    private var highestRevOnActiveBridge: Long = 0L
    private var highestProjectionOnActiveBridge: AcpConfigProjection? = null
    private val retiredBridgeIds = LinkedHashSet<String>()

    fun acceptOrNull(candidate: AcpVersionedConfigProjection?): AcpVersionedConfigProjection? {
        if (candidate == null) return null
        if (candidate.bridgeId in retiredBridgeIds) return null
        val currentBridge = activeBridgeId
        if (currentBridge == null) {
            activeBridgeId = candidate.bridgeId
            highestRevOnActiveBridge = candidate.configRev
            highestProjectionOnActiveBridge = candidate.projection
            return candidate
        }
        if (candidate.bridgeId == currentBridge) {
            if (candidate.configRev < highestRevOnActiveBridge) return null
            if (candidate.configRev == highestRevOnActiveBridge &&
                highestProjectionOnActiveBridge != null &&
                candidate.projection != highestProjectionOnActiveBridge
            ) {
                return null
            }
            highestRevOnActiveBridge = candidate.configRev
            highestProjectionOnActiveBridge = candidate.projection
            return candidate
        }
        retiredBridgeIds.add(currentBridge)
        if (retiredBridgeIds.size > MaxRetiredBridgeIdsPerObserver) {
            val oldest = retiredBridgeIds.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
        }
        activeBridgeId = candidate.bridgeId
        highestRevOnActiveBridge = candidate.configRev
        highestProjectionOnActiveBridge = candidate.projection
        return candidate
    }
}

private val verifyTurnPinCommand = RedisLuaScript(
    """
    $AcpLuaTurnMatchesPinPredicate
    local turn, watchdog, controls = unpack(KEYS)
    local agent, original, revertClock, turnClock, compactCmdId = unpack(ARGV)
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    if turnMatchesPin(turn, watchdog, controls, agent, original, revertClock, turnClock, compactCmdId, now, '0') then
        return 'ok'
    end
    return nil
    """.trimIndent(),
)

private val lookupLiveBindingCommand = RedisLuaScript(
    """
    $AcpLuaTurnMatchesPinPredicate
    local env, bridge, turn, watchdog, controls = unpack(KEYS)
    local lease, process, agent, original, revertClock, turnClock, compactCmdId,
        clientId, cwd, launchHash, expectedExternalId = unpack(ARGV)
    if redis.call('GET', env) ~= lease then return nil end
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    if not turnMatchesPin(turn, watchdog, controls, agent, original, revertClock, turnClock, compactCmdId, now, '0') then
        return nil
    end
    local b = redis.call('HMGET', bridge, 'owner', 'env', 'lease', 'state', 'attachment', 'config')
    if b[1] ~= process or b[2] ~= env or b[3] ~= lease or b[4] ~= 'ready' then return nil end
    if not b[5] or not b[5]:match('^[1-9][0-9]*$') or not b[6] then return nil end
    local ok, cfg = pcall(cjson.decode, b[6])
    if not ok or type(cfg) ~= 'table' then return nil end
    if cfg.clientConfigId ~= clientId or cfg.cwd ~= cwd or cfg.launchHash ~= launchHash then return nil end
    if type(cfg.externalSessionId) ~= 'string' or cfg.externalSessionId == '' then return nil end
    if expectedExternalId ~= '' and cfg.externalSessionId ~= expectedExternalId then return nil end
    return { b[5], cfg.externalSessionId }
    """.trimIndent(),
)

private val callLedgerCommand = RedisLuaScript(
    """
    $AcpLuaTurnMatchesPinPredicate
    local env, bridge, turn, watchdog, controls, pending = unpack(KEYS)
    local op, lease, process, original, callJson, attachment, externalId,
        revertClock, turnClock, compactCmdId, payload, extra, extra2, remainingTimeoutMsStr, allowCancelling = unpack(ARGV)
    local agent = string.match(pending, ':(%d+)$') or ''
    if agent == '' then return nil end
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    local p = redis.call('HMGET', pending,
        'lease', 'process', 'call', 'phase', 'revertClock', 'turnClock', 'compactCommandId',
        'attachment', 'externalSessionId', 'sealed',
        'lastStepIndex', 'lastStepKind', 'lastStepSha', 'promptAdmitted', 'cancelSeq')
    if not p[1] or not p[3] then return nil end
    if p[3] ~= callJson or p[5] ~= revertClock or p[6] ~= turnClock or (p[7] or '') ~= compactCmdId then
        return nil
    end
    if op == 'seal_call' then
        if payload ~= '' and p[8] and p[8] ~= '' and p[8] ~= payload then return nil end
        redis.call('HSET', pending, 'sealed', '1')
        return 'ok'
    end
    if op == 'clear_settled' then
        local rawTurn = redis.call('GET', turn)
        local deadline = tonumber(redis.call('ZSCORE', watchdog, agent) or '0')
        local stillLive = false
        if rawTurn and deadline and deadline > now then
            local okTurn, activeTurn = pcall(cjson.decode, rawTurn)
            if okTurn and type(activeTurn) == 'table' and activeTurn.type == 'active' and activeTurn.leaseId == original then
                stillLive = true
            end
        end
        if extra == '1' then
            if p[10] ~= '1' or stillLive then return nil end
        else
            if p[10] ~= '1' and stillLive then return nil end
        end
        redis.call('DEL', pending)
        return 'ok'
    end
    if op == 'revert_cancel_not_ready' then
        if (p[8] or '') ~= attachment or (p[9] or '') ~= externalId then return nil end
        local seq = tonumber(payload)
        local cur = tonumber(p[15] or '0')
        if not seq or seq < 1 or cur ~= seq then return nil end
        redis.call('HSET', pending, 'cancelSeq', string.format('%.0f', seq - 1))
        return 'ok'
    end
    if redis.call('GET', env) ~= lease or p[1] ~= lease or p[2] ~= process then return nil end
    if p[4] ~= 'running' then return nil end
    if (p[8] or '') ~= attachment or (p[9] or '') ~= externalId or attachment == '' or externalId == '' then
        return nil
    end
    local b = redis.call('HMGET', bridge, 'owner', 'env', 'lease', 'state', 'attachment', 'config')
    if b[1] ~= process or b[2] ~= env or b[3] ~= lease or b[4] ~= 'ready' or b[5] ~= attachment or not b[6] then
        return nil
    end
    local okCfg, cfg = pcall(cjson.decode, b[6])
    if not okCfg or type(cfg) ~= 'table' or cfg.externalSessionId ~= externalId then return nil end
    if not turnMatchesPin(turn, watchdog, controls, agent, original, revertClock, turnClock, compactCmdId, now, allowCancelling) then
        return nil
    end
    if op == 'stage_allowed' then
        if p[10] == '1' or compactCmdId ~= '' then return nil end
        if p[12] and p[12] ~= '' and p[12] ~= 'Configure' then return nil end
        return 'ok'
    end
    if op == 'check_monitor' then
        if p[10] == '1' or p[14] ~= '1' then return nil end
        return 'ok'
    end
    if op == 'admit_step' then
        if p[10] == '1' then return nil end
        local remainingMs = tonumber(remainingTimeoutMsStr)
        if not remainingMs or remainingMs < 1 or remainingMs > $MaxAcpLocalOperationTimeoutMillis then return nil end
        local stepIndex, stepKind, stepSha = payload, extra, extra2
        if not stepIndex:match('^0$') and not stepIndex:match('^[1-9][0-9]*$') then return nil end
        if #stepSha ~= 64 or not stepSha:match('^[0-9a-f]+$') then return nil end
        if stepKind == 'Configure' then
            -- Configure is valid for either Prompt or native Compact purpose.
        elseif stepKind == 'Prompt' then
            if compactCmdId ~= '' then return 'conflict' end
        elseif stepKind == 'Compact' then
            if compactCmdId == '' then return 'conflict' end
        else
            return nil
        end
        local prevIdx, prevKind, prevSha = p[11], p[12], p[13]
        if not prevIdx or prevIdx == '' then
            if stepIndex ~= '0' then return 'out_of_order' end
        else
            if prevIdx == stepIndex then
                return (prevKind == stepKind and prevSha == stepSha) and 'duplicate' or 'conflict'
            end
            if prevKind ~= 'Configure' then return 'out_of_order' end
            local prevNum, nextNum = tonumber(prevIdx), tonumber(stepIndex)
            if not prevNum or not nextNum or nextNum ~= prevNum + 1 then return 'out_of_order' end
        end
        redis.call('HSET', pending, 'lastStepIndex', stepIndex, 'lastStepKind', stepKind, 'lastStepSha', stepSha)
        if stepKind == 'Prompt' or stepKind == 'Compact' then
            redis.call('HSET', pending, 'promptAdmitted', '1')
        end
        return 'ok'
    end
    if op == 'record_cancel' then
        if p[14] ~= '1' then return nil end
        local seq = tonumber(payload)
        if not seq or seq < 1 then return nil end
        if seq >= 2 and extra ~= '1' then return 'needs_fence' end
        local prev = tonumber(p[15] or '0')
        if seq <= prev then return 'dup' end
        redis.call('HSET', pending, 'cancelSeq', string.format('%.0f', seq))
        return 'ok'
    end
    return nil
    """.trimIndent(),
)

private val enqueueCtrlRequest = RedisLuaScript(
    """
    local ownerKey, reqKey, queueKey = unpack(KEYS)
    local expectedOwner, reqId, payload, ttlStr, ctrlChan, queueTtlStr = unpack(ARGV)
    if redis.call('GET', ownerKey) ~= expectedOwner then return 'owner_changed' end
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    local ttl = tonumber(ttlStr)
    local queueTtl = tonumber(queueTtlStr)
    redis.call('SET', reqKey, payload, 'PX', ttl)
    redis.call('ZREMRANGEBYSCORE', queueKey, '-inf', now)
    redis.call('ZADD', queueKey, now + ttl, reqId)
    local curPttl = redis.call('PTTL', queueKey)
    if curPttl < queueTtl then redis.call('PEXPIRE', queueKey, queueTtl) end
    redis.call('PUBLISH', ctrlChan, reqId)
    return 'ok'
    """.trimIndent(),
)

private val claimCtrlRequest = RedisLuaScript(
    """
    local reqKey, queueKey, prioQueueKey = unpack(KEYS)
    local reqId = ARGV[1]
    local payload = redis.call('GET', reqKey)
    local pttl = 0
    if payload then
        pttl = redis.call('PTTL', reqKey)
        redis.call('DEL', reqKey)
    end
    redis.call('ZREM', queueKey, reqId)
    redis.call('ZREM', prioQueueKey, reqId)
    if not payload then return nil end
    return { payload, tostring(pttl) }
    """.trimIndent(),
)

private val retractCtrlRequest = RedisLuaScript(
    """
    local reqKey, queueKey, prioQueueKey = unpack(KEYS)
    local reqId = ARGV[1]
    local removed = redis.call('DEL', reqKey)
    redis.call('ZREM', queueKey, reqId)
    redis.call('ZREM', prioQueueKey, reqId)
    return removed
    """.trimIndent(),
)

private val writeCtrlReplyScript = RedisLuaScript(
    """
    local replyKey = KEYS[1]
    local replyJson, replyTtlStr, replyChan, reqId = unpack(ARGV)
    redis.call('SET', replyKey, replyJson, 'PX', tonumber(replyTtlStr))
    redis.call('PUBLISH', replyChan, reqId)
    return 'ok'
    """.trimIndent(),
)

private val getDelReplyScript = RedisLuaScript(
    """
    local replyKey = KEYS[1]
    local payload = redis.call('GET', replyKey)
    if payload then redis.call('DEL', replyKey) end
    return payload
    """.trimIndent(),
)

private val peekCtrlQueues = RedisLuaScript(
    """
    local prioQueueKey, queueKey = unpack(KEYS)
    local limit = tonumber(ARGV[1])
    local t = redis.call('TIME')
    local now = t[1] * 1000 + math.floor(t[2] / 1000)
    redis.call('ZREMRANGEBYSCORE', prioQueueKey, '-inf', now)
    redis.call('ZREMRANGEBYSCORE', queueKey, '-inf', now)
    local out = redis.call('ZRANGEBYSCORE', prioQueueKey, now, '+inf', 'LIMIT', 0, limit)
    local rem = limit - #out
    if rem > 0 then
        local normal = redis.call('ZRANGEBYSCORE', queueKey, now, '+inf', 'LIMIT', 0, rem)
        for i = 1, #normal do table.insert(out, normal[i]) end
    end
    return out
    """.trimIndent(),
)
