package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpBridgeDirectory
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameErrorKind
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchEnvironment
import io.github.stream29.kodex.utils.zlib.BlockCodecErrorKind
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficialSuspending
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

private val acpTransportLogger = KotlinLogging.logger {}

/** Closure metadata is diagnostic text, never a copy of the ACP payload. */
internal sealed class AcpBridgeCloseCause(
    val initiator: String,
    val reason: String,
    val notifyDaemon: Boolean,
    val urgentClose: Boolean = false,
) {
    data object LocalClose : AcpBridgeCloseCause("local-close", "Transport closed locally", true)
    data object ConsumerStopped : AcpBridgeCloseCause("local-close", "Incoming stream collector stopped", true)
    data object EmptyChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk must not be empty", true, urgentClose = true)
    class MalformedBinaryFrame(kind: AcpBinaryFrameErrorKind) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP binary frame ($kind)", true, urgentClose = true)
    class InvalidCompressedChunk(kind: BlockCodecErrorKind) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP compressed chunk ($kind)", true, urgentClose = true)
    data object OversizedChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk exceeds 64 KiB", true, urgentClose = true)
    data object OversizedLine : AcpBridgeCloseCause("line-limit-exceeded", "ACP JSON-RPC line exceeds 32 MiB", true, urgentClose = true)
    data object HandoffFull : AcpBridgeCloseCause("backpressure", "ACP bridge handoff full", true, urgentClose = true)
    data object LostOwner : AcpBridgeCloseCause("owner-lost", "ACP bridge retired or disconnected", true, urgentClose = true)
    class RemoteExit(val exitCode: Int?) :
        AcpBridgeCloseCause("remote-exit", "ACP process exited (exitCode=${exitCode ?: "unknown"})", false)
    class EnvironmentDisconnect(diagnostic: String) :
        AcpBridgeCloseCause("environment-disconnect", diagnostic, false)

    fun diagnostic(bridgeId: String): String =
        "ACP bridge closed: bridgeId=$bridgeId initiator=$initiator reason=$reason"
}

internal fun EnvironmentDescriptor.acpDescriptor(): AcpEnvironmentDescriptor = AcpEnvironmentDescriptor(
    environmentId.value, displayName, status == EnvironmentStatus.Online && connectionGeneration != null,
    connectionGeneration?.value,
)

internal class HubAcpEnvironmentBridgeProvider(
    private val runtimeBridge: CloudEnvironmentRuntimeBridge,
    private val invocationIdForAgent: (AgentId) -> String? = { null },
) : AcpEnvironmentBridgeProvider, AcpBridgeDirectory {
    // The synchronous provider contract projects the hub's MGET-backed snapshot. Launch and
    // authentication always fence against Redis itself, even when this view is catching up.
    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
        runtimeBridge.currentHub()?.environments?.value.orEmpty().map { it.acpDescriptor() }

    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
        when (val match = listAcpEnvironments().matchEnvironment(name, { it.environmentId }) { it.displayName }) {
            is CwdEnvironmentMatch.Unique -> match.environment
            else -> null
        }

    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        runtimeBridge.currentHub()?.environments?.value?.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor()

    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        runtimeBridge.currentHub()?.acp?.hasLiveBridge(agentId, invocationId, envId, generation) == true

    override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = runtimeBridge.currentHub()?.acp?.currentLiveAttachment(agentId, invocationId, envId, generation)

    override suspend fun publishAttachment(attachment: LiveAcpAttachment) {
        checkNotNull(runtimeBridge.currentHub()).acp.publishAttachment(attachment)
    }

    override suspend fun closeAgent(agentId: AgentId) {
        runtimeBridge.currentHub()?.acp?.closeAgent(agentId)
    }

    override suspend fun openTransport(
        environmentId: String, command: String, args: List<String>, agentId: AgentId?,
    ): Pair<Long, AcpTransport> = open(environmentId, command, args, agentId, agentId?.let(invocationIdForAgent))

    override suspend fun openTransport(
        environmentId: String, command: String, args: List<String>, agentId: AgentId, invocationId: String,
    ): Pair<Long, AcpTransport> {
        require(invocationId.isNotBlank()) { "An agent-bound ACP bridge needs an invocation ID." }
        return open(environmentId, command, args, agentId, invocationId)
    }

    private suspend fun open(
        environmentId: String, command: String, args: List<String>, agentId: AgentId?, invocationId: String?,
    ): Pair<Long, AcpTransport> {
        require(command.isNotBlank()) { "ACP bridge command must not be blank." }
        val mount = runtimeBridge.currentMount() ?: error("The ACP environment is no longer available.")
        val url = if (agentId == null) "" else mount.backendUrl().trim().also {
            check(it.isNotEmpty()) { "The ACP backend URL is not available." }
        }
        return mount.hub.acp.open(EnvironmentId(environmentId), command, args, agentId, invocationId, url)
    }
}

/** WS owner only. The shared reader cannot suspend on one bridge or launch a writer per frame. */
internal class EnvironmentAcpTransport(
    val bridgeId: String,
    private val live: LiveAgentSession,
    private val release: (EnvironmentAcpTransport) -> Unit,
) {
    private val closeCause = AtomicReference<AcpBridgeCloseCause?>(null)
    private val ready = CompletableDeferred<Unit>()
    val closed = CompletableDeferred<AcpBridgeCloseCause>()
    private val bytes = Channel<ByteArray>(RedisBoundedByteStream.MaxChunks)
    val isOpen: Boolean get() = closeCause.get() == null && !live.closed
    val cleanExit: Boolean get() = (closeCause.get() as? AcpBridgeCloseCause.RemoteExit)?.exitCode == 0

    fun markReady() { ready.complete(Unit) }
    suspend fun awaitReady() { ready.await() }

    fun acceptChunk(chunk: ByteArray): AcpBridgeCloseCause? {
        if (!isOpen) return null
        if (chunk.isEmpty()) return AcpBridgeCloseCause.EmptyChunk
        if (chunk.size > AcpStreamMaxChunkBytes) return AcpBridgeCloseCause.OversizedChunk
        val sent = bytes.trySend(chunk)
        return if (sent.isFailure && !sent.isClosed && isOpen) AcpBridgeCloseCause.HandoffFull else null
    }

    suspend fun relayFromDaemon(output: RedisBoundedByteStream.Endpoint) {
        for (chunk in bytes) output.send(chunk)
    }

    suspend fun relayToDaemon(rawChunk: ByteArray) {
        if (cleanExit) throw CancellationException("ACP process exited")
        check(isOpen)
        val encoded = compressBlockIfBeneficialSuspending(rawChunk, ZlibFormat.Zlib)
        val wire = encodeAcpBinaryFrame(
            generation = live.generation,
            bridgeId = bridgeId,
            encoding = if (encoded.compressed) AcpBinaryEncoding.Zlib else AcpBinaryEncoding.Identity,
            payload = encoded.bytes,
        )
        if (!live.outgoing.sendAcpBinaryFrame(bridgeId, wire, ::isOpen)) {
            if (cleanExit) throw CancellationException("ACP process exited")
            error("ACP bridge disconnected: $bridgeId")
        }
    }

    fun end(cause: AcpBridgeCloseCause): Boolean {
        if (!closeCause.compareAndSet(null, cause)) return false
        val diagnostic = cause.diagnostic(bridgeId)
        release(this)
        // Exited(0) follows the final stdout frame on the same WS. Closing the channel
        // preserves that ordered prefix; cancellation deliberately discards it on faults.
        if (cleanExit) bytes.close() else bytes.cancel(CancellationException(diagnostic))
        ready.completeExceptionally(IllegalStateException(diagnostic))
        acpTransportLogger.info { diagnostic.singleLineDiagnostic() }
        if (cause.notifyDaemon && !live.closed) {
            val frame = EnvironmentControlFrame.AcpBridgeClose(live.generation, bridgeId)
            if (cause.urgentClose) live.outgoing.enqueueUrgentAcpClose(frame)
            else live.outgoing.enqueueAcpCloseBarrier(frame)
        }
        closed.complete(cause)
        return true
    }
}

/** Worker only. The protocol reader, prompt gate and cancel writer all stay on this side. */
internal class RedisAcpTransport(
    override val bridgeId: String,
    private val c2d: RedisBoundedByteStream.Endpoint,
    private val d2c: RedisBoundedByteStream.Endpoint,
) : AcpTransport {
    private val sendLock = Mutex()
    private val reason = AtomicReference<String?>(null)
    val closed = CompletableDeferred<AcpBridgeCloseCause?>()
    override val isOpen: Boolean get() = reason.get() == null

    private fun checkOpen() {
        reason.get()?.let { throw CancellationException(it) }
    }

    override val incomingLines: Flow<String> = flow {
        checkOpen()
        val decoder = AcpStreamLineDecoder(AcpStreamMaxLineBytes)
        try {
            d2c.consume { chunk ->
                checkOpen()
                // Returning from this callback acknowledges *this chunk*, including when the
                // decoder has only a partial line. A single line may span eight Redis windows.
                val lines = try {
                    decoder.feed(chunk)
                } catch (_: AcpStreamLineDecoder.LineTooLongException) {
                    end(AcpBridgeCloseCause.OversizedLine)
                    error(checkNotNull(reason.get()))
                }
                for (line in lines) {
                    checkOpen()
                    emit(line)
                }
            }
            // Only a clean process exit finishes d2c. Keep the stream alive until the WS
            // replica sees the receipt and retires the route, rather than racing its read
            // with our own cancellation of both endpoints.
            d2c.complete("")
            closed.await()
        } catch (failure: java.io.IOException) {
            checkOpen()
            throw failure
        } finally {
            end(AcpBridgeCloseCause.ConsumerStopped)
        }
    }

    override suspend fun sendLine(jsonRpcLine: String) = sendLock.withLock {
        checkOpen()
        val line = (jsonRpcLine + '\n').encodeToByteArray()
        require(line.size - 1 <= AcpStreamMaxLineBytes) { "ACP JSON-RPC line exceeds 32 MiB" }
        try {
            c2d.send(line)
        } catch (failure: Throwable) {
            // A failed write may have published a prefix. Never append a new RPC to it.
            end(AcpBridgeCloseCause.LostOwner)
            throw failure
        }
    }

    fun disconnect(diagnostic: String) {
        if (reason.compareAndSet(null, diagnostic)) closed.complete(null)
    }

    private fun end(cause: AcpBridgeCloseCause) {
        if (reason.compareAndSet(null, cause.diagnostic(bridgeId))) closed.complete(cause)
    }

    override fun close() = end(AcpBridgeCloseCause.LocalClose)
}
