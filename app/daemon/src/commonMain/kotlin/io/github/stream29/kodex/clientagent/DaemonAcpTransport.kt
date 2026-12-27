package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpStreamLineDecoder
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.acp.contract.AcpV1Bridge
import io.github.stream29.kodex.env.protocol.AcpBridgeEvent
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    override val isOpen: Boolean get() = !stopped.isCompleted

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
        try {
            // Bound the complete line, not each fragment, and never interleave two JSON-RPC records.
            withTimeout(timeoutMs) {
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

    override fun closeUrgently() {
        if (stopped.complete(Unit)) {
            chunks.cancel()
            abort()
        }
    }

    override fun close() {
        if (stopped.complete(Unit)) {
            // The stdout pump owns natural EOF and must still drain stderr and observe exit.
            if (chunks.close()) abort()
        }
    }
}
