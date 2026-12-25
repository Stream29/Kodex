package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emitAll
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.isVisibleTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

public interface RemoteAcpBridgeTransport : AcpBridgeDirectory {
    public suspend fun open(
        id: EnvironmentId, command: String, args: List<String>, agent: AgentId?, invocationId: String?, url: String,
        turnLease: TurnLeaseId? = null,
    ): Pair<Long, AcpTransport>
}

public interface AcpEnvironmentMount {
    public val acp: RemoteAcpBridgeTransport
    public val environments: List<EnvironmentDescriptor>
    public fun backendUrl(): String
}

internal fun EnvironmentDescriptor.acpDescriptor(): AcpEnvironmentDescriptor? {
    val resource = owner ?: return null
    if (resource == ResourceOwner.Platform || status == EnvironmentStatus.Revoked) return null
    return AcpEnvironmentDescriptor(
        environmentId.value, displayName, status == EnvironmentStatus.Online && connectionGeneration != null,
        resource, connectionGeneration?.value,
    )
}

internal fun AcpEnvironmentMount.canDispatch(environmentId: String): Boolean {
    val caller = currentUserOrNull() ?: return false
    val target = environments.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor() ?: return false
    return target.online && target.owner.isVisibleTo(caller)
}

public class HubAcpEnvironmentBridgeProvider(
    private val currentMount: () -> AcpEnvironmentMount?,
    private val invocationIdForAgent: (AgentId) -> String? = { null },
    private val environments: Flow<List<EnvironmentDescriptor>> = emptyFlow(),
) : AcpEnvironmentBridgeProvider, AcpBridgeDirectory {
    // The synchronous provider contract projects the hub's MGET-backed snapshot. Launch and
    // authentication always fence against Redis itself, even when this view is catching up.
    public override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> =
        currentMount()?.environments.orEmpty().mapNotNull { it.acpDescriptor() }

    public override fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>> =
        environments.map { descriptors -> descriptors.mapNotNull { it.acpDescriptor() } }.distinctUntilChanged()

    public override fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor? =
        currentMount()?.environments?.firstOrNull { it.environmentId.value == environmentId }?.acpDescriptor()

    public override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        currentMount()?.acp?.hasLiveBridge(agentId, invocationId, envId, generation) == true

    public override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = currentMount()?.acp?.currentLiveAttachment(agentId, invocationId, envId, generation)

    public override suspend fun publishAttachment(write: AcpProjectionWrite): Boolean =
        checkNotNull(currentMount()).acp.publishAttachment(write)

    public override fun observeProjection(agentId: AgentId, environmentId: String): Flow<AcpConfigProjection?> = flow {
        val directory = currentMount()?.acp
        if (directory == null) emit(null) else emitAll(directory.observeProjection(agentId, environmentId))
    }

    public override suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement? =
        currentMount()?.acp?.captureProcess(agentId)

    public override suspend fun openTransport(
        environmentId: String, command: String, args: List<String>, agentId: AgentId?,
    ): Pair<Long, AcpTransport> = open(environmentId, command, args, agentId, agentId?.let(invocationIdForAgent))

    public override suspend fun openTransport(
        environmentId: String, command: String, args: List<String>, agentId: AgentId, invocationId: String,
    ): Pair<Long, AcpTransport> {
        require(invocationId.isNotBlank()) { "An agent-bound ACP bridge needs an invocation ID." }
        return open(environmentId, command, args, agentId, invocationId)
    }

    private suspend fun open(
        environmentId: String, command: String, args: List<String>, agentId: AgentId?, invocationId: String?,
    ): Pair<Long, AcpTransport> {
        require(command.isNotBlank()) { "ACP bridge command must not be blank." }
        val mount = currentMount() ?: error("The ACP environment is no longer available.")
        if (!mount.canDispatch(environmentId)) throw AcpEnvironmentOfflineException(environmentId)
        val url = if (agentId == null) "" else mount.backendUrl().trim().also {
            check(it.isNotEmpty()) { "The ACP backend URL is not available." }
        }
        val lease = agentId?.let { id ->
            checkNotNull(currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == id }).lease
        }
        return mount.acp.open(EnvironmentId(environmentId), command, args, agentId, invocationId, url, lease)
    }
}

public class RemoteAcpTransport(
    public override val bridgeId: String,
    private val send: suspend (ByteArray) -> Unit,
    private val consume: suspend (suspend (ByteArray) -> Unit) -> String,
    private val complete: suspend (String) -> Unit,
) : AcpTransport {
    private val sendLock = Mutex()
    private val reason = AtomicReference<String?>(null)
    public val closed: CompletableDeferred<AcpBridgeCloseCause?> = CompletableDeferred()
    public override val isOpen: Boolean get() = reason.get() == null

    private fun checkOpen() {
        reason.get()?.let { throw CancellationException(it) }
    }

    public override val incomingLines: Flow<String> = flow {
        checkOpen()
        val decoder = AcpStreamLineDecoder(AcpStreamMaxLineBytes)
        try {
            consume { chunk ->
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
            complete("")
            closed.await()
        } catch (failure: java.io.IOException) {
            checkOpen()
            throw failure
        } finally {
            end(AcpBridgeCloseCause.ConsumerStopped)
        }
    }

    public override suspend fun sendLine(jsonRpcLine: String): Unit = sendLock.withLock {
        checkOpen()
        val line = (jsonRpcLine + '\n').encodeToByteArray()
        require(line.size - 1 <= AcpStreamMaxLineBytes) { "ACP JSON-RPC line exceeds 32 MiB" }
        try {
            send(line)
        } catch (failure: Throwable) {
            // A failed write may have published a prefix. Never append a new RPC to it.
            end(AcpBridgeCloseCause.LostOwner)
            throw failure
        }
    }

    public fun disconnect(diagnostic: String) {
        if (reason.compareAndSet(null, diagnostic)) closed.complete(null)
    }

    private fun end(cause: AcpBridgeCloseCause) {
        if (reason.compareAndSet(null, cause.diagnostic(bridgeId))) closed.complete(cause)
    }

    public fun closeUrgently(): Unit = end(AcpBridgeCloseCause.LostOwner)

    public override fun close(): Unit = end(AcpBridgeCloseCause.LocalClose)
}
