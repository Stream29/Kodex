package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentDescriptor
import io.github.stream29.kodex.acp.backend.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class HubAcpEnvironmentBridgeProvider(
    private val hub: EnvironmentConnectionHub,
    private val backendUrlProvider: () -> String = hub.backendUrlProvider,
) : AcpEnvironmentBridgeProvider {
    override fun listAcpEnvironments(): List<AcpEnvironmentDescriptor> = hub.listEnvironments().map { env ->
        val generation = hub.activeGeneration(env.environmentId)
        AcpEnvironmentDescriptor(
            environmentId = env.environmentId.value,
            displayName = env.displayName,
            online = env.status == EnvironmentStatus.Online && generation == env.connectionGeneration,
            agyAcp = env.capabilities.agyAcp,
            generation = generation?.value,
        )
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
        command: String?,
        args: List<String>,
        sessionId: AcpSessionId?,
    ): Pair<Long, AcpTransport> {
        val (live, transport, environment) = synchronized(hub.stateLock) {
            val live = hub.liveSessions[EnvironmentId(environmentId)]?.takeIf { !it.closed }
                ?: error("The ACP environment is no longer available.")
            if (command.isNullOrBlank()) {
                check(live.capabilities.agyAcp) { "The environment does not support agy ACP." }
            } else {
                check(live.supportsAcpClientProfiles) { "The environment daemon must be upgraded to use ACP client profiles." }
            }
            val sessionWithCredentials = sessionId?.takeIf { live.supportsAcpBridgeEnvironment }
            val transport = EnvironmentAcpTransport(live, sessionWithCredentials) { closed ->
                synchronized(hub.stateLock) { live.acpBridges.remove(closed.bridgeId, closed) }
                closed.hostKey?.let(hub.acpCliRegistry::revoke)
            }
            live.acpBridges[transport.bridgeId] = transport
            try {
                val environment = transport.hostKey?.let { host ->
                    val backendUrl = backendUrlProvider().trim()
                    check(backendUrl.isNotEmpty()) { "The ACP backend URL is not available." }
                    mapOf(
                        "KODEX_ACP_SESSION_ID" to host.sessionId.value.toString(),
                        "KODEX_BACKEND_URL" to backendUrl,
                        "KODEX_BACKEND_TOKEN" to hub.acpCliRegistry.issue(host),
                    )
                }.orEmpty()
                Triple(live, transport, environment)
            } catch (failure: Throwable) {
                transport.end("Failed to prepare ACP bridge", notifyDaemon = false)
                throw failure
            }
        }
        try {
            val ready = withTimeoutOrNull(10_000) {
                live.outgoing.send(
                    EnvironmentControlFrame.AcpBridgeOpen(live.generation, transport.bridgeId, command, args, environment),
                )
                transport.awaitReady()
                true
            }
            check(ready == true && transport.isOpen) { "The environment did not open its ACP bridge." }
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
    sessionId: AcpSessionId?,
    private val release: (EnvironmentAcpTransport) -> Unit,
) : AcpTransport {
    override val bridgeId: String = UUID.randomUUID().toString()
    val hostKey: AcpCliHostKey? = sessionId?.let { AcpCliHostKey(it, bridgeId, live.environmentId, live.generation) }
    private val open = AtomicBoolean(true)
    private val ready = CompletableDeferred<Unit>()
    private val bytes = Channel<ByteArray>(32)
    private val sendLock = Mutex()
    private val frameOverhead = EnvironmentControlJson.encodeToString(
        EnvironmentControlFrame.serializer(), EnvironmentControlFrame.AcpStreamChunk(live.generation, bridgeId, ""),
    ).length
    private val chunkSize = ((live.capabilities.maxFrameBytes - frameOverhead) / 4 * 3).coerceAtMost(64 * 1024)

    override val isOpen: Boolean get() = open.get() && !live.closed

    override val incomingLines: Flow<String> = flow {
        val decoder = AcpStreamLineDecoder()
        var pendingBytes = 0
        try {
            bytes.consumeAsFlow().collect { chunk ->
                for (byte in chunk) {
                    pendingBytes = if (byte == '\n'.code.toByte()) 0 else pendingBytes + 1
                    check(pendingBytes <= 32 * 1024 * 1024) { "ACP JSON-RPC line exceeds the stream limit." }
                }
                for (line in decoder.feed(chunk)) emit(line)
            }
        } finally {
            close()
        }
    }

    fun markReady() { ready.complete(Unit) }
    suspend fun awaitReady() { ready.await() }

    fun acceptChunk(encoded: String): Boolean {
        if (!isOpen) return true
        if (encoded.length > ((64 * 1024 + 2) / 3) * 4) return false
        val chunk = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return false }
        return chunk.size <= 64 * 1024 && bytes.trySend(chunk).isSuccess
    }

    override suspend fun sendLine(jsonRpcLine: String) = sendLock.withLock {
        check(chunkSize > 0) { "The environment frame limit is too small for ACP." }
        val line = (jsonRpcLine + '\n').encodeToByteArray()
        for (offset in line.indices step chunkSize) {
            check(isOpen) { "ACP bridge is closed." }
            val encoded = Base64.getEncoder().encodeToString(line.copyOfRange(offset, minOf(line.size, offset + chunkSize)))
            live.outgoing.send(EnvironmentControlFrame.AcpStreamChunk(live.generation, bridgeId, encoded))
        }
    }

    fun end(message: String, notifyDaemon: Boolean): Boolean {
        if (!open.compareAndSet(true, false)) return false
        release(this)
        ready.completeExceptionally(IllegalStateException(message))
        bytes.cancel()
        if (notifyDaemon && !live.closed) {
            val frame = EnvironmentControlFrame.AcpBridgeClose(live.generation, bridgeId)
            if (live.outgoing.trySend(frame).isFailure) {
                CoroutineScope(live.wsSession.coroutineContext).launch {
                    runCatching { live.outgoing.send(frame) }
                }
            }
        }
        return true
    }

    override fun close() {
        end("ACP bridge closed", notifyDaemon = true)
    }
}
