package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpMethodPrompt
import io.github.stream29.kodex.acp.contract.AcpMethodSetConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptNotAttemptedException
import io.github.stream29.kodex.acp.contract.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.acp.contract.AcpV1Bridge
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.acpWriteContentSha256
import io.github.stream29.kodex.env.protocol.AcpBridgeEvent
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Single-use Daemon-local write permit bound to one exact `(generation, bridgeId, binding, step)`
 * and consumed inside [DaemonAcpTransport.sendLineWithTimeout] under the serialized writer lock
 * immediately before bytes touch stdin (§7).
 */
internal class DaemonAcpWritePermit(
    val generation: ConnectionGeneration,
    val bridgeId: String,
    val binding: AcpCallBinding,
    val step: AcpWriteStep,
    val expectedParams: JsonObject,
    val deadline: TimeSource.Monotonic.ValueTimeMark,
    val verifyAndConsume: suspend (remainingTimeoutMs: Long) -> String?,
) {
    val expectedMethod: String
        get() = when (step.kind) {
            AcpWriteKind.Configure -> AcpMethodSetConfigOption
            AcpWriteKind.Prompt, AcpWriteKind.Compact -> AcpMethodPrompt
        }
}

internal class AcpWritePermitRejectedException(
    val timedOut: Boolean,
    message: String,
) : AcpPromptNotAttemptedException(message)

/** The host retains sole ownership of the pipes, process termination and exit confirmation. */
internal class DaemonAcpTransport(
    override val bridgeId: String,
    private val generation: ConnectionGeneration,
    private val writeAndFlush: suspend (ByteArray) -> Unit,
    private val abort: () -> Unit,
) : AcpTransport {
    private val chunks = Channel<ByteArray>(Channel.RENDEZVOUS)
    private val readerDone = CompletableDeferred<Unit>()
    private val stopped = CompletableDeferred<Unit>()
    private val writer = Mutex()
    private val permitLock = SynchronizedObject()
    private var armedPermit: DaemonAcpWritePermit? = null
    override val isOpen: Boolean get() = !stopped.isCompleted

    fun armWritePermit(permit: DaemonAcpWritePermit): Boolean = synchronized(permitLock) {
        if (!isOpen || permit.generation != generation || permit.bridgeId != bridgeId || armedPermit != null) {
            return@synchronized false
        }
        armedPermit = permit
        true
    }

    fun disarmWritePermit(permit: DaemonAcpWritePermit) = synchronized(permitLock) {
        if (armedPermit === permit) armedPermit = null
    }

    fun clearWritePermitsForCall(callId: ExecutionCallId) = synchronized(permitLock) {
        if (armedPermit?.binding?.call?.callId == callId) armedPermit = null
    }

    fun clearAllWritePermits() = synchronized(permitLock) {
        armedPermit = null
    }

    fun start(scope: CoroutineScope, owner: DaemonAcpOwner?): AcpV1Bridge {
        var revision = 0L
        // The host does not start the stdout pump until this function returns.
        lateinit var bridge: AcpV1Bridge
        bridge = AcpV1Bridge(
            scope, this,
            onConfigOptions = { session, options ->
                check(revision < Long.MAX_VALUE) { "ACP configuration revision exhausted" }
                owner?.observe(AcpBridgeEvent.Config(generation, bridgeId, session, ++revision, options))
            },
            onSessionUpdate = { update ->
                if (update.updateType == "available_commands_update") {
                    owner?.observeCompact(update.externalSessionId, bridge.supportsSlashCommand("compact"))
                }
                owner?.observeUpdate(update)
            },
        )
        bridge.onReaderEnd { readerDone.complete(Unit) }
        return bridge
    }

    override val incomingLines: Flow<String> = flow {
        val decoder = AcpStreamLineDecoder(AcpStreamMaxLineBytes)
        for (chunk in chunks) {
            for (line in decoder.feed(chunk)) emit(line)
        }
    }

    suspend fun accept(bytes: ByteArray) { chunks.send(bytes) }

    fun finishOutput() { chunks.close() }

    suspend fun awaitReader() { readerDone.await() }

    override suspend fun sendLine(jsonRpcLine: String) =
        sendLineWithTimeout(jsonRpcLine, MaxAcpLocalOperationTimeoutMillis)

    suspend fun sendCancelLine(externalSessionId: String, timeoutMs: Long = MaxAcpLocalCancelWriteMillis) {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", externalSessionId) })
        }
        sendLineWithTimeout(AcpContractJson.encodeToString(JsonObject.serializer(), notif), timeoutMs)
    }

    suspend fun sendLineWithTimeout(jsonRpcLine: String, timeoutMs: Long) = writer.withLock {
        require(timeoutMs in 1L..MaxAcpLocalOperationTimeoutMillis) {
            "ACP write timeoutMs=$timeoutMs must be within 1..$MaxAcpLocalOperationTimeoutMillis."
        }
        currentCoroutineContext().ensureActive()
        check(isOpen) { "ACP transport closed" }
        val bytes = (jsonRpcLine + '\n').encodeToByteArray()
        require(bytes.size - 1 <= AcpStreamMaxLineBytes) { "ACP JSON-RPC line exceeds 32 MiB" }
        val effectiveTimeoutMs = verifyAndConsumeMutationPermit(jsonRpcLine, timeoutMs)
        try {
            // Bound the complete line, not each fragment, and never interleave two JSON-RPC records.
            withTimeout(effectiveTimeoutMs) {
                var offset = 0
                while (offset < bytes.size) {
                    currentCoroutineContext().ensureActive()
                    check(isOpen) { "ACP transport closed" }
                    val end = minOf(offset + AcpStreamMaxChunkBytes, bytes.size)
                    writeAndFlush(if (end == bytes.size && offset == 0) bytes else bytes.copyOfRange(offset, end))
                    offset = end
                }
            }
        } catch (failure: Throwable) {
            // A prefix may already be in the pipe. Never follow it with another request.
            closeUrgently()
            throw failure
        }
    }

    /**
     * Enforces single-use last-writer verification for mutating ACP JSON-RPC writes right before
     * bytes touch stdin. Rejections throw [AcpWritePermitRejectedException] (a subclass of
     * [AcpPromptNotAttemptedException]) without tearing down a healthy transport.
     */
    private suspend fun verifyAndConsumeMutationPermit(jsonRpcLine: String, requestedTimeoutMs: Long): Long {
        val obj = runCatching { AcpContractJson.parseToJsonElement(jsonRpcLine) as? JsonObject }.getOrNull()
            ?: throw IllegalArgumentException("ACP JSON-RPC line must be a JSON object.")
        val method = (obj["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return requestedTimeoutMs
        if (method != AcpMethodPrompt && method != AcpMethodSetConfigOption) return requestedTimeoutMs
        val permit = synchronized(permitLock) { armedPermit.also { armedPermit = null } }
            ?: throw AcpWritePermitRejectedException(false, "Missing single-use ACP write permit for '$method'.")
        if (permit.generation != generation || permit.bridgeId != bridgeId) {
            throw AcpWritePermitRejectedException(false, "ACP write permit does not match transport generation/bridge.")
        }
        if (method != permit.expectedMethod) {
            throw AcpWritePermitRejectedException(false, "ACP write method '$method' does not match permitted '${permit.expectedMethod}'.")
        }
        val params = obj["params"] as? JsonObject
            ?: throw AcpWritePermitRejectedException(false, "ACP write '$method' is missing JSON-RPC params object.")
        if (params != permit.expectedParams) {
            throw AcpWritePermitRejectedException(false, "ACP write '$method' generated params diverged from frozen permit.")
        }
        if (acpWriteContentSha256(method, params) != permit.step.contentSha256) {
            throw AcpWritePermitRejectedException(false, "ACP write '$method' digest diverged from frozen step.")
        }
        val remainingMs = (-permit.deadline.elapsedNow()).inWholeMilliseconds
        if (remainingMs <= 0L) {
            throw AcpWritePermitRejectedException(true, "ACP write deadline expired before serialized wire send.")
        }
        val effectiveTimeoutMs = minOf(requestedTimeoutMs, remainingMs).coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        permit.verifyAndConsume(effectiveTimeoutMs)?.let { throw AcpWritePermitRejectedException(false, it) }
        return effectiveTimeoutMs
    }

    override fun closeUrgently() {
        clearAllWritePermits()
        if (stopped.complete(Unit)) {
            chunks.cancel()
            abort()
        }
    }

    override fun close() {
        clearAllWritePermits()
        if (stopped.complete(Unit)) {
            // The stdout pump owns natural EOF and must still drain stderr and observe exit.
            if (chunks.close()) abort()
        }
    }
}
