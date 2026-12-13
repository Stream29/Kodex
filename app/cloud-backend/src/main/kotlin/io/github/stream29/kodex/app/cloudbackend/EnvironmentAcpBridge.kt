package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameErrorKind
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours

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
    class RemoteExit(exitCode: Int?) :
        AcpBridgeCloseCause("remote-exit", "ACP process exited (exitCode=${exitCode ?: "unknown"})", false)
    class EnvironmentDisconnect(diagnostic: String) :
        AcpBridgeCloseCause("environment-disconnect", diagnostic, false)

    fun diagnostic(bridgeId: String): String =
        "ACP bridge closed: bridgeId=$bridgeId initiator=$initiator reason=$reason"
}

internal class HubAcpEnvironmentBridgeProvider(
    private val runtimeBridge: CloudEnvironmentRuntimeBridge,
    private val invocationIdForAgent: (AgentId) -> String? = { null },
) : AcpEnvironmentBridgeProvider {
    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> {
        val hub = runtimeBridge.currentHub() ?: return emptyList()
        return hub.listEnvironments().map { env ->
            val generation = hub.activeGeneration(env.environmentId)
            AcpEnvironmentDescriptor(
                environmentId = env.environmentId.value,
                displayName = env.displayName,
                online = env.status == EnvironmentStatus.Online && generation == env.connectionGeneration,
                generation = generation?.value,
            )
        }
    }

    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
        listAcpEnvironments().let { environments ->
            environments.firstOrNull { it.environmentId == name }
                ?: environments.singleOrNull { it.displayName == name }
        }

    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        listAcpEnvironments().firstOrNull { it.environmentId == environmentId }

    override suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId?,
    ): Pair<Long, AcpTransport> =
        open(environmentId, command, args, agentId, agentId?.let(invocationIdForAgent))

    override suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId,
        invocationId: String,
    ): Pair<Long, AcpTransport> {
        require(invocationId.isNotBlank()) { "An agent-bound ACP bridge needs an invocation ID." }
        return open(environmentId, command, args, agentId, invocationId)
    }

    private suspend fun open(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId?,
        invocationId: String?,
    ): Pair<Long, AcpTransport> {
        require(command.isNotBlank()) { "ACP bridge command must not be blank." }
        val mount = runtimeBridge.currentMount() ?: error("The ACP environment is no longer available.")
        val hub = mount.hub
        val (live, transport) = synchronized(hub.stateLock) {
            val live = hub.liveSessions[EnvironmentId(environmentId)]?.takeIf { !it.closed }
                ?: error("The ACP environment is no longer available.")
            val transport = EnvironmentAcpTransport(live) { closed ->
                synchronized(hub.stateLock) { live.acpBridges.remove(closed.bridgeId, closed) }
            }
            live.acpBridges[transport.bridgeId] = transport
            live to transport
        }
        try {
            val environment = agentId?.let { id ->
                val backendUrl = mount.backendUrl().trim()
                check(backendUrl.isNotEmpty()) { "The ACP backend URL is not available." }
                val scopedToken = if (invocationId != null) {
                    val credential = hub.agentCliRegistry.issue(
                        hostKey = AgentCliHostKey(
                            agentId = id,
                            invocationId = invocationId,
                            environmentId = live.environmentId,
                            connectionGeneration = live.generation,
                        ),
                        ttl = 12.hours,
                    )
                    transport.bindCredential { hub.agentCliRegistry.revokeByCredentialId(credential.credentialId) }
                    credential.plaintextToken
                } else {
                    ""
                }
                mapOf(
                    "KODEX_AGENT_ID" to id.value.toString(),
                    KodexInvocationIdEnvironmentVariable to invocationId.orEmpty(),
                    "KODEX_BACKEND_URL" to backendUrl,
                    "KODEX_BACKEND_TOKEN" to scopedToken,
                )
            }.orEmpty()
            val ready = withTimeoutOrNull(10_000) {
                check(
                    live.outgoing.sendControl(
                        EnvironmentControlFrame.AcpBridgeOpen(live.generation, transport.bridgeId, command, args, environment),
                    ),
                ) { "The ACP environment is no longer available." }
                transport.awaitReady()
                true
            }
            transport.checkOpen()
            check(ready == true) { "The environment did not open its ACP bridge." }
            return live.generation.value to transport
        } catch (failure: Throwable) {
            transport.close()
            throw failure
        }
    }
}

/** One ordered byte stream, bound to the socket and never redirected to a replacement connection. */
internal class EnvironmentAcpTransport(
    private val live: LiveAgentSession,
    private val release: (EnvironmentAcpTransport) -> Unit,
) : AcpTransport {
    override val bridgeId: String = UUID.randomUUID().toString()
    private val closeCause = AtomicReference<AcpBridgeCloseCause?>(null)
    private val revokeCredential = AtomicReference<(() -> Unit)?>(null)
    private val ready = CompletableDeferred<Unit>()
    // The shared WebSocket reader must never wait for an individual ACP consumer.
    private val bytes = Channel<ByteArray>(Channel.UNLIMITED)
    private val sendLock = Mutex()

    override val isOpen: Boolean get() = closeCause.get() == null && !live.closed

    override val incomingLines: Flow<String> = flow {
        val decoder = AcpStreamLineDecoder()
        var pendingBytes = 0
        try {
            for (chunk in bytes) {
                for (byte in chunk) {
                    pendingBytes = if (byte == '\n'.code.toByte()) 0 else pendingBytes + 1
                    if (pendingBytes > AcpStreamMaxLineBytes) {
                        val cause = AcpBridgeCloseCause.OversizedLine
                        if (end(cause)) error(cause.diagnostic(bridgeId))
                        throw CancellationException(checkNotNull(closeCause.get()).diagnostic(bridgeId))
                    }
                }
                for (line in decoder.feed(chunk)) emit(line)
            }
        } finally {
            end(AcpBridgeCloseCause.ConsumerStopped)
        }
    }

    fun markReady() { ready.complete(Unit) }
    suspend fun awaitReady() { ready.await() }

    fun bindCredential(revoke: () -> Unit) {
        check(revokeCredential.compareAndSet(null, revoke))
        if (closeCause.get() != null) revokeCredential.getAndSet(null)?.invoke()
    }

    /** Returns a protocol error, not a close racing with an otherwise valid raw chunk. */
    fun acceptChunk(chunk: ByteArray): AcpBridgeCloseCause? {
        if (!isOpen) return null
        if (chunk.isEmpty()) return AcpBridgeCloseCause.EmptyChunk
        if (chunk.size > AcpStreamMaxChunkBytes) return AcpBridgeCloseCause.OversizedChunk
        bytes.trySend(chunk) // An unlimited channel can reject only after close.
        return null
    }

    fun checkOpen() {
        check(isOpen) {
            closeCause.get()?.diagnostic(bridgeId)
                ?: live.disconnect?.let {
                    AcpBridgeCloseCause.EnvironmentDisconnect(it.describe(live.environmentId, live.generation)).diagnostic(bridgeId)
                }
                ?: "ACP environment is disconnected: bridgeId=$bridgeId"
        }
    }

    override suspend fun sendLine(jsonRpcLine: String) = sendLock.withLock {
        val line = (jsonRpcLine + '\n').encodeToByteArray()
        for (offset in line.indices step AcpStreamMaxChunkBytes) {
            checkOpen()
            val rawChunk = line.copyOfRange(offset, minOf(line.size, offset + AcpStreamMaxChunkBytes))
            val encoded = compressBlockIfBeneficialSuspending(
                input = rawChunk,
                format = ZlibFormat.Zlib,
            )
            val wireEncoding = if (encoded.compressed) AcpBinaryEncoding.Zlib else AcpBinaryEncoding.Identity
            val wireBytes = encodeAcpBinaryFrame(
                generation = live.generation,
                bridgeId = bridgeId,
                encoding = wireEncoding,
                payload = encoded.bytes,
            )
            val sent = live.outgoing.sendAcpBinaryFrame(
                bridgeId = bridgeId,
                wireBytes = wireBytes,
                isStillOpen = ::isOpen,
            )
            if (!sent) {
                checkOpen()
                error("ACP environment is disconnected: bridgeId=$bridgeId")
            }
        }
    }

    fun end(cause: AcpBridgeCloseCause): Boolean {
        if (!closeCause.compareAndSet(null, cause)) return false
        val diagnostic = cause.diagnostic(bridgeId)
        release(this)
        // cancel, rather than close, drops all queued chunks even if no collector ever starts.
        bytes.cancel(CancellationException(diagnostic))
        ready.completeExceptionally(IllegalStateException(diagnostic))
        revokeCredential.getAndSet(null)?.invoke()
        acpTransportLogger.info { diagnostic.singleLineDiagnostic() }
        if (cause.notifyDaemon && !live.closed) {
            val frame = EnvironmentControlFrame.AcpBridgeClose(live.generation, bridgeId)
            if (cause.urgentClose) {
                live.outgoing.enqueueUrgentAcpClose(frame)
            } else {
                live.outgoing.enqueueAcpCloseBarrier(frame)
            }
        }
        return true
    }

    override fun close() {
        end(AcpBridgeCloseCause.LocalClose)
    }
}
