package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.environment.host.AcpBridgeCloseCause
import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpBridgeDirectory
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.matchEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

private val acpTransportLogger = KotlinLogging.logger {}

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
        runtimeBridge.currentHub()?.channel?.inventory?.environmentsFlow?.value.orEmpty().map { it.acpDescriptor() }

    override fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
        when (val match = listAcpEnvironments().matchEnvironment(name, { it.environmentId }) { it.displayName }) {
            is CwdEnvironmentMatch.Unique -> match.environment
            else -> null
        }

    override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        runtimeBridge.currentHub()?.channel?.inventory?.environmentsFlow?.value?.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor()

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
