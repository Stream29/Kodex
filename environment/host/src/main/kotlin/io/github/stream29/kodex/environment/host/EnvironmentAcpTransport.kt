package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameErrorKind
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.utils.zlib.BlockCodecErrorKind
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficialSuspending
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

private val acpTransportLogger = KotlinLogging.logger {}

/** Closure metadata is diagnostic text, never a copy of the ACP payload. */
public sealed class AcpBridgeCloseCause(
    public val initiator: String,
    public val reason: String,
    public val notifyDaemon: Boolean,
    public val urgentClose: Boolean = false,
) {
    public data object LocalClose : AcpBridgeCloseCause("local-close", "Transport closed locally", true)
    public data object ConsumerStopped : AcpBridgeCloseCause("local-close", "Incoming stream collector stopped", true)
    public data object EmptyChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk must not be empty", true, urgentClose = true)
    public class MalformedBinaryFrame(kind: AcpBinaryFrameErrorKind) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP binary frame ($kind)", true, urgentClose = true)
    public class InvalidCompressedChunk(kind: BlockCodecErrorKind) :
        AcpBridgeCloseCause("malformed-frame", "Invalid ACP compressed chunk ($kind)", true, urgentClose = true)
    public data object OversizedChunk : AcpBridgeCloseCause("malformed-frame", "ACP chunk exceeds 64 KiB", true, urgentClose = true)
    public data object OversizedLine : AcpBridgeCloseCause("line-limit-exceeded", "ACP JSON-RPC line exceeds 32 MiB", true, urgentClose = true)
    public data object HandoffFull : AcpBridgeCloseCause("backpressure", "ACP bridge handoff full", true, urgentClose = true)
    public data object LostOwner : AcpBridgeCloseCause("owner-lost", "ACP bridge retired or disconnected", true, urgentClose = true)
    public class RemoteExit(public val exitCode: Int?) :
        AcpBridgeCloseCause("remote-exit", "ACP process exited (exitCode=${exitCode ?: "unknown"})", false)
    public class EnvironmentDisconnect(diagnostic: String) :
        AcpBridgeCloseCause("environment-disconnect", diagnostic, false)

    public fun diagnostic(bridgeId: String): String =
        "ACP bridge closed: bridgeId=$bridgeId initiator=$initiator reason=$reason"
}

/** WS owner only. The shared reader cannot suspend on one bridge or launch a writer per frame. */
public class EnvironmentAcpTransport internal constructor(
    maxChunks: Int,
    public val bridgeId: String,
    private val live: LiveAgentSession,
    private val release: (EnvironmentAcpTransport) -> Unit,
) {
    private val closeCause = AtomicReference<AcpBridgeCloseCause?>(null)
    private val ready = CompletableDeferred<Unit>()
    public val closed: CompletableDeferred<AcpBridgeCloseCause> = CompletableDeferred<AcpBridgeCloseCause>()
    private val bytes = Channel<ByteArray>(maxChunks)
    public val isOpen: Boolean get() = closeCause.get() == null && !live.closed
    public val cleanExit: Boolean get() = (closeCause.get() as? AcpBridgeCloseCause.RemoteExit)?.exitCode == 0

    internal fun markReady() { ready.complete(Unit) }
    public suspend fun awaitReady() { ready.await() }

    internal fun acceptChunk(chunk: ByteArray): AcpBridgeCloseCause? {
        if (!isOpen) return null
        if (chunk.isEmpty()) return AcpBridgeCloseCause.EmptyChunk
        if (chunk.size > AcpStreamMaxChunkBytes) return AcpBridgeCloseCause.OversizedChunk
        val sent = bytes.trySend(chunk)
        return if (sent.isFailure && !sent.isClosed && isOpen) AcpBridgeCloseCause.HandoffFull else null
    }

    public suspend fun relayFromDaemon(send: suspend (ByteArray) -> Unit) {
        for (chunk in bytes) send(chunk)
    }

    public suspend fun relayToDaemon(rawChunk: ByteArray) {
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

    public fun end(cause: AcpBridgeCloseCause): Boolean {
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
