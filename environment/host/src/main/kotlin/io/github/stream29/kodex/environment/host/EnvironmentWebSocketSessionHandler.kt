@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFragmentAssembler
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameErrorKind
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.validateAgentHandshake
import io.github.stream29.kodex.utils.zlib.BlockCodecErrorKind
import io.github.stream29.kodex.utils.zlib.BlockCodecException
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.decompressBlockSuspending
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private val wsSessionLogger = KotlinLogging.logger {}

private const val HandshakeTimeoutMillis: Long = 10_000L
private const val MaxAgentHelloPrecheckChars: Int = 256 * 1024
internal const val DefaultControlOutgoingMaxBytes: Long = 16L * 1024L * 1024L
internal const val DefaultAcpDataOutgoingMaxFrames: Int = 64
internal const val DefaultAcpDataOutgoingMaxBytes: Long = 4L * 1024L * 1024L
private const val MaxConsecutiveControlBeforeAcpTurn: Int = 8
internal const val CloseHandshakeTimeoutMillis: Long = 500L
private const val UnroutableBinaryLogWindowMillis: Long = 5_000L

internal enum class ControlEnqueueResult {
    Enqueued,
    NeedSpace,
    Closed,
}

internal sealed interface OutboundWsItem {
    data class Control(val frame: EnvironmentControlFrame) : OutboundWsItem
    class AcpData(val bridgeId: String, val frame: EnvironmentFrame.Binary) : OutboundWsItem
    class AcpCloseBarrier(
        val frame: EnvironmentFrame.Text,
        val controlFrame: EnvironmentControlFrame.AcpBridgeClose,
    ) : OutboundWsItem
}

/**
 * Single-writer outbound mailbox for one [LiveAgentSession]:
 * - Independent coalescing heartbeat slot (never blocks, never consumes queue slots).
 * - Bounded byte-budget `controlOutgoing` queue (FIFO ordering for config sync, dispatches, cancels, urgent closes).
 * - Bounded backpressure `acpDataOutgoing` queue (binary ACP stream frames + serialized normal close tail barriers).
 */
internal class AgentSessionOutgoing(
    private val generation: ConnectionGeneration,
    controlMaxBytes: Long = DefaultControlOutgoingMaxBytes,
    acpDataMaxFrames: Int = DefaultAcpDataOutgoingMaxFrames,
    acpDataMaxBytes: Long = DefaultAcpDataOutgoingMaxBytes,
) {
    private enum class OutboundLane {
        Control,
        AcpAck,
        AcpData,
    }

    private sealed interface AcpLaneEntry {
        val bridgeId: String

        class Data(
            override val bridgeId: String,
            val frame: EnvironmentFrame.Binary,
        ) : AcpLaneEntry

        class CloseBarrier(
            override val bridgeId: String,
            val frame: EnvironmentFrame.Text,
            val controlFrame: EnvironmentControlFrame.AcpBridgeClose,
        ) : AcpLaneEntry
    }

    private data class QueuedItem<T>(val value: T, val bytes: Long)

    private class BoundedLane<T>(val maxFrames: Int, val maxBytes: Long) {
        val queue = ArrayDeque<QueuedItem<T>>()
        val waiters = ArrayDeque<CompletableDeferred<Unit>>()
        var bytes: Long = 0L

        fun hasCapacity(frameBytes: Long): Boolean =
            queue.isEmpty() || (queue.size < maxFrames && bytes + frameBytes <= maxBytes)

        fun push(value: T, frameBytes: Long) {
            queue.addLast(QueuedItem(value, frameBytes))
            bytes += frameBytes
        }

        fun pop(): T {
            val item = queue.removeFirst()
            bytes -= item.bytes
            return item.value
        }

        fun removeMatching(predicate: (T) -> Boolean): Long {
            var reclaimed = 0L
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (predicate(item.value)) {
                    reclaimed += item.bytes
                    iterator.remove()
                }
            }
            bytes -= reclaimed
            return reclaimed
        }

        fun drainWaiters(): List<CompletableDeferred<Unit>> =
            if (waiters.isEmpty()) emptyList() else buildList(waiters.size) { while (waiters.isNotEmpty()) add(waiters.removeFirst()) }

        fun clear(): List<CompletableDeferred<Unit>> {
            queue.clear()
            bytes = 0L
            return drainWaiters()
        }
    }

    private val lock = Any()
    private val heartbeatPending = AtomicBoolean(false)
    private val heartbeatTimestampEpochMillis = AtomicLong(0L)
    private val writerWakeup = Channel<Unit>(Channel.CONFLATED)
    private val control = BoundedLane<EnvironmentControlFrame>(Int.MAX_VALUE, controlMaxBytes)
    private val acpData = BoundedLane<AcpLaneEntry>(acpDataMaxFrames, acpDataMaxBytes)
    private val pendingAcpAcks = LinkedHashMap<String, Long>()
    private val sealedAcpBridges = mutableSetOf<String>()
    private var consecutiveControlWrites: Int = 0
    private var consecutiveAcpAckWrites: Int = 0
    private var closed: Boolean = false

    fun requestHeartbeat(timestampEpochMillis: Long) {
        heartbeatTimestampEpochMillis.set(timestampEpochMillis)
        heartbeatPending.set(true)
        writerWakeup.trySend(Unit)
    }

    fun enqueueAcpAck(bridgeId: String, ackedChunks: Long): Boolean {
        require(bridgeId.isNotBlank()) { "ACP bridge ack bridgeId must not be blank." }
        require(ackedChunks > 0L) { "ACP bridge ackedChunks must be positive, got $ackedChunks." }
        val updated = synchronized(lock) {
            if (closed || bridgeId in sealedAcpBridges) return false
            val current = pendingAcpAcks[bridgeId]
            if (current == null || ackedChunks > current) {
                pendingAcpAcks[bridgeId] = ackedChunks
                true
            } else {
                false
            }
        }
        if (updated) writerWakeup.trySend(Unit)
        return true
    }

    fun sealAcpBridge(bridgeId: String) {
        val waiters = synchronized(lock) {
            if (closed) return
            sealedAcpBridges += bridgeId
            pendingAcpAcks.remove(bridgeId)
            acpData.removeMatching { it is AcpLaneEntry.Data && it.bridgeId == bridgeId }
            acpData.drainWaiters()
        }
        waiters.forEach { it.complete(Unit) }
    }

    suspend fun awaitControlCapacity(frameBytes: Long): Boolean = awaitLaneCapacity(control, frameBytes)

    fun tryEnqueueControl(
        frame: EnvironmentControlFrame,
        frameBytes: Long = estimateControlFrameBytes(frame),
    ): ControlEnqueueResult {
        val result = synchronized(lock) {
            if (closed) return ControlEnqueueResult.Closed
            if (!control.hasCapacity(frameBytes)) return ControlEnqueueResult.NeedSpace
            control.push(frame, frameBytes)
            ControlEnqueueResult.Enqueued
        }
        writerWakeup.trySend(Unit)
        return result
    }

    suspend fun sendControl(frame: EnvironmentControlFrame): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        while (true) {
            if (!awaitLaneCapacity(control, frameBytes)) return false
            when (tryEnqueueControl(frame, frameBytes)) {
                ControlEnqueueResult.Enqueued -> return true
                ControlEnqueueResult.Closed -> return false
                ControlEnqueueResult.NeedSpace -> continue
            }
        }
    }

    fun enqueueConfigSync(frame: EnvironmentControlFrame.McpStdioConfigSync): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        val waiters = synchronized(lock) {
            if (closed) return false
            val reclaimed = control.removeMatching { it is EnvironmentControlFrame.McpStdioConfigSync }
            control.push(frame, frameBytes)
            if (reclaimed > 0L) control.drainWaiters() else emptyList()
        }
        waiters.forEach { it.complete(Unit) }
        writerWakeup.trySend(Unit)
        return true
    }

    fun enqueuePriorityControl(frame: EnvironmentControlFrame): Boolean {
        if (frame is EnvironmentControlFrame.AcpBridgeClose) {
            return enqueueUrgentAcpClose(frame)
        }
        val frameBytes = estimateControlFrameBytes(frame)
        synchronized(lock) {
            if (closed) return false
            control.push(frame, frameBytes)
        }
        writerWakeup.trySend(Unit)
        return true
    }

    fun enqueueUrgentAcpClose(frame: EnvironmentControlFrame.AcpBridgeClose): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        val waiters = synchronized(lock) {
            if (closed) return false
            sealedAcpBridges += frame.bridgeId
            pendingAcpAcks.remove(frame.bridgeId)
            acpData.removeMatching { it is AcpLaneEntry.Data && it.bridgeId == frame.bridgeId }
            control.push(frame, frameBytes)
            acpData.drainWaiters()
        }
        waiters.forEach { it.complete(Unit) }
        writerWakeup.trySend(Unit)
        return true
    }

    fun enqueueAcpCloseBarrier(frame: EnvironmentControlFrame.AcpBridgeClose): Boolean {
        val encodedBytes = EnvironmentControlJson
            .encodeToString(EnvironmentControlFrame.serializer(), frame)
            .encodeToByteArray()
        val barrier = AcpLaneEntry.CloseBarrier(
            bridgeId = frame.bridgeId,
            frame = EnvironmentFrame.Text(fin = true, data = encodedBytes),
            controlFrame = frame,
        )
        val frameBytes = encodedBytes.size.toLong()
        val waiters = synchronized(lock) {
            if (closed) return false
            sealedAcpBridges += frame.bridgeId
            pendingAcpAcks.remove(frame.bridgeId)
            acpData.push(barrier, frameBytes)
            acpData.drainWaiters()
        }
        waiters.forEach { it.complete(Unit) }
        writerWakeup.trySend(Unit)
        return true
    }

    fun removeUnsentDispatch(callId: ExecutionCallId): Boolean {
        val waiters = synchronized(lock) {
            val reclaimed = control.removeMatching { (it as? EnvironmentControlFrame.DispatchCall)?.callId == callId }
            if (reclaimed > 0L) control.drainWaiters() else return false
        }
        waiters.forEach { it.complete(Unit) }
        return true
    }

    suspend fun sendAcpBinaryFrame(
        bridgeId: String,
        wireBytes: ByteArray,
        isStillOpen: () -> Boolean = { true },
    ): Boolean {
        val binaryFrame = EnvironmentFrame.Binary(fin = true, data = wireBytes)
        val frameBytes = wireBytes.size.toLong()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isStillOpen()) return false
            val waiter = synchronized(lock) {
                if (closed || bridgeId in sealedAcpBridges || !isStillOpen()) return false
                if (acpData.hasCapacity(frameBytes)) {
                    acpData.push(AcpLaneEntry.Data(bridgeId, binaryFrame), frameBytes)
                    null
                } else {
                    CompletableDeferred<Unit>().also { acpData.waiters.addLast(it) }
                }
            }
            if (waiter == null) {
                writerWakeup.trySend(Unit)
                return true
            }
            awaitWaiter(acpData, waiter)
        }
    }

    suspend fun nextItemOrNull(): OutboundWsItem? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (heartbeatPending.getAndSet(false)) {
                if (synchronized(lock) { closed }) return null
                return OutboundWsItem.Control(
                    EnvironmentControlFrame.Heartbeat(generation, heartbeatTimestampEpochMillis.get()),
                )
            }
            var popped: OutboundWsItem? = null
            var waiters: List<CompletableDeferred<Unit>> = emptyList()
            val isClosed = synchronized(lock) {
                if (closed) {
                    true
                } else {
                    val hasControl = control.queue.isNotEmpty()
                    val hasAck = pendingAcpAcks.isNotEmpty()
                    val hasAcpData = acpData.queue.isNotEmpty()
                    val hasOtherThanAck = hasControl || hasAcpData
                    val lane = when {
                        !hasControl && !hasAck && !hasAcpData -> null
                        hasAck && (!hasOtherThanAck || consecutiveAcpAckWrites == 0) -> OutboundLane.AcpAck
                        hasAcpData && (!hasControl || consecutiveControlWrites >= MaxConsecutiveControlBeforeAcpTurn) ->
                            OutboundLane.AcpData
                        hasControl -> OutboundLane.Control
                        hasAck -> OutboundLane.AcpAck
                        else -> OutboundLane.AcpData
                    }
                    when (lane) {
                        OutboundLane.AcpAck -> {
                            val iterator = pendingAcpAcks.entries.iterator()
                            val entry = iterator.next()
                            iterator.remove()
                            popped = OutboundWsItem.Control(
                                EnvironmentControlFrame.AcpBridgeAck(
                                    generation = generation,
                                    bridgeId = entry.key,
                                    ackedChunks = entry.value,
                                ),
                            )
                            consecutiveAcpAckWrites = if (hasOtherThanAck) consecutiveAcpAckWrites + 1 else 0
                        }
                        OutboundLane.AcpData -> {
                            popped = when (val entry = acpData.pop()) {
                                is AcpLaneEntry.Data -> OutboundWsItem.AcpData(entry.bridgeId, entry.frame)
                                is AcpLaneEntry.CloseBarrier -> OutboundWsItem.AcpCloseBarrier(entry.frame, entry.controlFrame)
                            }
                            consecutiveControlWrites = 0
                            consecutiveAcpAckWrites = 0
                            waiters = acpData.drainWaiters()
                        }
                        OutboundLane.Control -> {
                            popped = OutboundWsItem.Control(control.pop())
                            consecutiveControlWrites = if (hasAcpData) consecutiveControlWrites + 1 else 0
                            consecutiveAcpAckWrites = 0
                            waiters = control.drainWaiters()
                        }
                        null -> Unit
                    }
                    false
                }
            }
            waiters.forEach { it.complete(Unit) }
            if (popped != null) return popped
            if (isClosed) return null
            if (writerWakeup.receiveCatching().isClosed) return null
        }
    }

    fun closeAndCollectUnsentCallIds(): Set<ExecutionCallId> {
        val unsentCallIds = linkedSetOf<ExecutionCallId>()
        val allWaiters = synchronized(lock) {
            closed = true
            heartbeatPending.set(false)
            sealedAcpBridges.clear()
            pendingAcpAcks.clear()
            consecutiveControlWrites = 0
            consecutiveAcpAckWrites = 0
            for (item in control.queue) {
                (item.value as? EnvironmentControlFrame.DispatchCall)?.let { unsentCallIds += it.callId }
            }
            control.clear() + acpData.clear()
        }
        allWaiters.forEach { it.complete(Unit) }
        writerWakeup.close()
        return unsentCallIds
    }

    fun close() {
        closeAndCollectUnsentCallIds()
    }

    internal fun pollControlForTest(): EnvironmentControlFrame? {
        val (frame, waiters) = synchronized(lock) {
            if (control.queue.isEmpty()) return null
            control.pop() to control.drainWaiters()
        }
        waiters.forEach { it.complete(Unit) }
        return frame
    }

    internal fun acpDataQueuedBytesForTest(): Long = synchronized(lock) { acpData.bytes }

    internal fun acpDataQueuedFramesForTest(): Int = synchronized(lock) { acpData.queue.size }

    internal fun pendingAcpAckCountForTest(): Int = synchronized(lock) { pendingAcpAcks.size }

    private suspend fun <T> awaitLaneCapacity(lane: BoundedLane<T>, frameBytes: Long): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            val waiter = synchronized(lock) {
                if (closed) return false
                if (lane.hasCapacity(frameBytes)) return true
                CompletableDeferred<Unit>().also { lane.waiters.addLast(it) }
            }
            awaitWaiter(lane, waiter)
        }
    }

    private suspend fun <T> awaitWaiter(lane: BoundedLane<T>, waiter: CompletableDeferred<Unit>) {
        try {
            waiter.await()
        } catch (cancel: CancellationException) {
            synchronized(lock) { lane.waiters.remove(waiter) }
            throw cancel
        }
    }
}

private fun Map<String, String>.estimatedEnvBytes(): Long = entries.sumOf { (key, value) ->
    key.encodeToByteArray().size.toLong() + value.encodeToByteArray().size + 8L
}

internal fun estimateControlFrameBytes(frame: EnvironmentControlFrame): Long = when (frame) {
    is EnvironmentControlFrame.DispatchCall -> {
        val envBytes = frame.injectedEnv.estimatedEnvBytes()
        val opBytes = when (val op = frame.operation) {
            is EnvironmentOperation.ApplyPatch -> op.patch.length.toLong() + op.workingDirectory.length.toLong()
            is EnvironmentOperation.InvokeEnvironmentHook -> op.payloadJson.length.toLong() + op.command.length.toLong()
            is EnvironmentOperation.SpawnTerminal ->
                op.command.encodeToByteArray().size.toLong() + op.workingDirectory.encodeToByteArray().size + op.env.estimatedEnvBytes()
            is EnvironmentOperation.WriteTerminal -> op.chars.length.toLong()
            is EnvironmentOperation.McpCallTool -> op.arguments.toString().length.toLong()
            else -> 256L
        }
        (opBytes + envBytes + 256L).coerceAtLeast(256L)
    }
    is EnvironmentControlFrame.McpStdioConfigSync ->
        (frame.servers.entries.sumOf { (k, v) -> k.length.toLong() + v.command.length.toLong() + 32L } + 128L)
            .coerceAtLeast(256L)
    is EnvironmentControlFrame.AcpBridgeOpen ->
        (frame.command.length.toLong() + frame.args.sumOf { it.length.toLong() + 4L } +
            frame.environment.estimatedEnvBytes() + 128L)
            .coerceAtLeast(256L)
    else -> 256L
}

public class LiveAgentSession internal constructor(
    public val environmentId: EnvironmentId,
    internal val tokenId: String,
    public val generation: ConnectionGeneration,
    internal val kodexHome: String,
    internal val wsSession: EnvironmentFrameSession,
    internal val outgoing: AgentSessionOutgoing = AgentSessionOutgoing(generation),
    @Volatile internal var lastActivityEpochMillis: Long,
    @Volatile internal var sessionJob: Job? = null,
    @Volatile internal var closed: Boolean = false,
) {
    @Volatile internal var disconnect: EnvironmentDisconnect? = null
    public fun owner(replicaId: String): EnvironmentOwner = EnvironmentOwner(generation, replicaId, kodexHome)
    internal val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    // Accessed only under the hub state lock.
    internal val acpBridges: MutableMap<String, EnvironmentAcpTransport> = mutableMapOf()
}

public suspend fun EnvironmentChannel.runAgentWebSocketSession(
    session: EnvironmentFrameSession,
    tokenContext: AuthenticatedTokenContext,
    expectedProtocolVersion: String,
) {
    val firstRead = withTimeoutOrNull(HandshakeTimeoutMillis) {
        runCatching { session.receive() }.also { currentCoroutineContext().ensureActive() }
    }
    val firstFrame = firstRead?.getOrNull()
    if (firstFrame !is EnvironmentFrame.Text) {
        val reason = when {
            firstRead == null -> "Timed out after ${HandshakeTimeoutMillis}ms waiting for agent_hello."
            firstFrame == null -> listOfNotNull(
                "Connection ended before agent_hello.",
                readWebSocketCloseDiagnostic(session),
                firstRead.exceptionOrNull()?.let { "Transport failure: ${diagnostics.describe(it)}" },
            ).joinToString(" ")
            else -> "Expected a text agent_hello frame, got ${firstFrame::class.simpleName}."
        }
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = reason,
        )
        return
    }
    val mismatchedVersion = mismatchedAgentHelloProtocolVersion(firstFrame.data.decodeToString(), expectedProtocolVersion)
    if (mismatchedVersion != null) {
        sendHandshakeRejection(
            session,
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            unsupportedProtocolMessage(mismatchedVersion, expectedProtocolVersion),
        )
        return
    }
    val decodedFirst = try {
        EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(firstFrame.data.decodeToString())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Malformed agent_hello frame: ${describeEnvironmentFrameFailure(failure)}",
        )
        return
    }
    val hello = decodedFirst as? EnvironmentControlFrame.AgentHello
    if (hello == null) {
        sendHandshakeRejection(
            session = session,
            code = HandshakeErrorCode.INVALID_HELLO,
            message = "Expected agent_hello as initial frame, got ${decodedFirst::class.simpleName}.",
        )
        return
    }
    val loopJob = Job(currentCoroutineContext()[Job])
    var publishedSession: LiveAgentSession? = null
    var transportFailure: Throwable? = null

    try {
        // Gate Hello admission and revokeEnvironment under a shared per-environment admission lock.
        val admittedSession = admissionLockFor(hello.environmentId).withLock {
            val isRevoked = withContext(store.ioDispatcher) {
                store.isEnvironmentRevoked(hello.environmentId)
            }
            val rejection = validateAgentHandshake(
                hello = hello,
                token = tokenContext,
                backendInstanceId = backendInstanceId,
                isEnvironmentRevoked = isRevoked,
                expectedProtocolVersion = expectedProtocolVersion,
            )
            if (rejection != null) {
                sendHandshakeRejection(
                    session = session,
                    code = rejection,
                    message = handshakeRejectionMessage(rejection, hello, backendInstanceId, expectedProtocolVersion),
                )
                return@withLock null
            }

            withContext(store.ioDispatcher) {
                store.upsertEnvironment(
                    environmentId = hello.environmentId,
                    displayName = hello.displayName,
                    osPlatform = hello.osPlatform,
                    hostname = hello.hostname,
                )
                if (hello.discoveredShells.isNotEmpty() || hello.hostDefaultShell != null) {
                    onShellsDiscovered.sync(
                        environmentId = hello.environmentId,
                        discoveredShells = hello.discoveredShells,
                        hostDefaultShell = hello.hostDefaultShell,
                    )
                }
            }
            val nextGeneration = withContext(store.ioDispatcher) {
                store.nextConnectionGeneration(hello.environmentId)
            }
            if (nextGeneration == null) {
                sendHandshakeRejection(
                    session = session,
                    code = HandshakeErrorCode.ENVIRONMENT_REVOKED,
                    message = "Environment '${hello.environmentId}' has been revoked.",
                )
                return@withLock null
            }

            val previous = synchronized(stateLock) { liveSessions[hello.environmentId] }
            if (previous != null) detachSession(previous, DisconnectReason.GenerationSuperseded)
            if (!retirePreviousOwner(hello.environmentId, nextGeneration, tokenContext.tokenId)) return@withLock null
            val welcome = EnvironmentControlFrame.BackendWelcome(
                protocolVersion = expectedProtocolVersion,
                backendInstanceId = backendInstanceId,
                environmentId = hello.environmentId,
                connectionGeneration = nextGeneration,
                heartbeatIntervalMillis = config.heartbeatIntervalMillis,
                deadTimeoutMillis = config.deadTimeoutMillis,
            )
            // Send BackendWelcome BEFORE publishing LiveAgentSession so no dispatch can race ahead
            // of Welcome and failed welcomes never publish a live session.
            try {
                session.sendControl(welcome)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                wsSessionLogger.warn(diagnostics.forLog(error)) {
                    "Could not send BackendWelcome to '${hello.environmentId}' generation=${nextGeneration.value}."
                }
                return@withLock null
            }

            val nowMs = clock.now().toEpochMilliseconds()
            val created = LiveAgentSession(
                environmentId = hello.environmentId,
                tokenId = tokenContext.tokenId,
                generation = nextGeneration,
                kodexHome = hello.kodexHome,
                wsSession = session,
                lastActivityEpochMillis = nowMs,
                sessionJob = loopJob,
            )
            // Install cleanup before issuing SET: a cancelled await can still have acquired the lease.
            publishedSession = created
            if (!owners.claim(hello.environmentId, created.owner(replicaId))) return@withLock null
            if (!isCurrent(created)) return@withLock null
            synchronized(stateLock) {
                liveSessions[hello.environmentId] = created
                onStdioConnected(created.environmentId, created.generation, created.outgoing::enqueueConfigSync)
            }
            inventory.refreshEnvironments()
            created
        } ?: return

        withContext(loopJob) {
            runEnvironmentSessionTasks(
                {
                    while (true) {
                        val outgoingItem = admittedSession.outgoing.nextItemOrNull() ?: break
                        when (outgoingItem) {
                            is OutboundWsItem.Control -> session.sendControl(outgoingItem.frame)
                            is OutboundWsItem.AcpData -> session.send(outgoingItem.frame)
                            is OutboundWsItem.AcpCloseBarrier -> session.send(outgoingItem.frame)
                        }
                    }
                },
                { sessionHeartbeatWatchdog(this@runAgentWebSocketSession, admittedSession) },
                { maintainOwnership(admittedSession) },
                { runEnvironmentCommands(admittedSession) },
                { processIncomingAgentFrames(this@runAgentWebSocketSession, session, admittedSession) },
            )
        }
    } catch (cancel: CancellationException) {
        val current = publishedSession
        if (current?.closed == false) transportFailure = cancel.cause ?: cancel
        if (current == null || !current.closed || !currentCoroutineContext().isActive) {
            throw cancel
        }
    } catch (failure: Exception) {
        if (publishedSession == null) throw failure
        transportFailure = failure
    } finally {
        val current = publishedSession
        if (current != null) {
            withContext(NonCancellable) {
                if (!current.closed) {
                    val details = listOfNotNull(
                        readWebSocketCloseDiagnostic(session),
                        transportFailure?.let { "Transport failure: ${diagnostics.describe(it)}" },
                    ).joinToString(" ").ifBlank { "WebSocket ended without a close reason." }
                    val disconnect = EnvironmentDisconnect(DisconnectReason.SocketClosed, details)
                    val failure = transportFailure
                    if (failure == null) {
                        wsSessionLogger.debug { disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic() }
                    } else {
                        wsSessionLogger.warn(diagnostics.forLog(failure)) {
                            disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic()
                        }
                    }
                    detachSession(current, disconnect.reason, disconnect.details)
                }
                try {
                    inventory.refreshEnvironments()
                } catch (failure: Exception) {
                    wsSessionLogger.warn(diagnostics.forLog(failure)) { "Could not refresh environment inventory after disconnect." }
                }
            }
        }
        loopJob.cancel()
    }
}

/** A subscription timeout cancels only its own child. Observe every exit, including cancellation and EOF. */
internal suspend fun runEnvironmentSessionTasks(vararg tasks: suspend CoroutineScope.() -> Unit) = coroutineScope {
    val running = tasks.map { async(block = it) }
    try {
        select<Unit> {
            for (task in running) task.onAwait { }
        }
    } finally {
        running.forEach { it.cancel() }
    }
}

private suspend fun EnvironmentChannel.retirePreviousOwner(
    id: EnvironmentId,
    generation: ConnectionGeneration,
    tokenId: String,
): Boolean {
    // PostgreSQL has already fenced older generations. Compare-delete only that exact lease:
    // a crashed replica cannot acknowledge takeover within the daemon's handshake deadline.
    val previous = owners.current(id)
    if (previous != null) {
        if (previous.generation >= generation) return false
        owners.release(id, previous)
    }
    return withContext(store.ioDispatcher) {
        store.isCurrentGeneration(id, generation) && auth.isTokenActive(tokenId)
    }
}

private suspend fun EnvironmentChannel.isCurrent(live: LiveAgentSession): Boolean =
    withContext(store.ioDispatcher) { store.isCurrentGeneration(live.environmentId, live.generation) }

/** PG, never the notification payload, fences a superseded connection even when the hint was lost. */
private suspend fun EnvironmentChannel.maintainOwnership(live: LiveAgentSession) {
    val id = live.environmentId
    val owner = live.owner(replicaId)
    owners.withSubscription(owners.takeover(id), capacity = 1) { signals ->
        while (!live.closed) {
            if (!isCurrent(live) || !owners.renew(id, owner)) {
                detachSession(live, DisconnectReason.GenerationSuperseded)
                return@withSubscription
            }
            withTimeoutOrNull(minOf(config.heartbeatIntervalMillis, 15_000L)) { signals.receive() }
        }
    }
}

private suspend fun EnvironmentChannel.readWebSocketCloseDiagnostic(session: EnvironmentFrameSession): String? =
    try {
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) { session.awaitClose() }?.let(::describeWebSocketClose)
    } catch (failure: Exception) {
        if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
        "Could not read WebSocket close reason: ${diagnostics.describe(failure)}"
    }

internal fun describeWebSocketClose(close: EnvironmentClose): String =
    "WebSocket close code=${close.code}" +
        close.message.takeIf(String::isNotBlank)
            ?.let { ", reason=${it.protectEnvironmentDiagnostic().boundDiagnostic()}" }.orEmpty()

/** Neither a converter wrapper nor a domain constructor may echo untrusted frame values. */
internal fun describeEnvironmentFrameFailure(failure: Throwable): String =
    generateSequence(failure) { it.cause?.takeUnless { cause -> cause === it } }
        .take(8)
        .map { cause ->
            val type = cause.javaClass.simpleName.ifEmpty { cause.javaClass.name }
            if (cause is SerializationException) "$type: ${cause.serializationDiagnostic()}" else type
        }.joinToString("; caused by ")

private suspend fun CoroutineScope.sessionHeartbeatWatchdog(
    hub: EnvironmentChannel,
    newSession: LiveAgentSession,
) {
    val checkPeriodMs = minOf(
        hub.config.heartbeatIntervalMillis,
        (hub.config.deadTimeoutMillis / 4L).coerceAtLeast(20L),
    ).coerceAtLeast(20L)
    var lastSentHeartbeatMs = hub.clock.now().toEpochMilliseconds()
    while (isActive && !newSession.closed) {
        delay(checkPeriodMs)
        val now = hub.clock.now().toEpochMilliseconds()
        val elapsedSinceActivity = now - newSession.lastActivityEpochMillis
        if (elapsedSinceActivity >= hub.config.deadTimeoutMillis) {
            wsSessionLogger.warn {
                "Heartbeat timeout for environment '${newSession.environmentId}' " +
                    "generation=${newSession.generation} (idle=${elapsedSinceActivity}ms)"
            }
            hub.detachSession(
                newSession,
                DisconnectReason.HeartbeatTimeout,
                "No activity for ${elapsedSinceActivity}ms (timeout=${hub.config.deadTimeoutMillis}ms).",
            )
            break
        }
        if (now - lastSentHeartbeatMs >= hub.config.heartbeatIntervalMillis) {
            lastSentHeartbeatMs = now
            newSession.outgoing.requestHeartbeat(now)
        }
    }
}

private suspend fun CoroutineScope.processIncomingAgentFrames(
    hub: EnvironmentChannel,
    session: EnvironmentFrameSession,
    receivingSession: LiveAgentSession,
) {
    var persistedAt = receivingSession.lastActivityEpochMillis
    val acpAssembler = AcpBinaryFragmentAssembler()
    var lastUnroutableLogMs = Long.MIN_VALUE
    var suppressedUnroutable = 0L

    fun logUnroutable(nowMs: Long, message: () -> String) {
        if (lastUnroutableLogMs == Long.MIN_VALUE || nowMs - lastUnroutableLogMs >= UnroutableBinaryLogWindowMillis) {
            val suppressed = suppressedUnroutable
            suppressedUnroutable = 0L
            lastUnroutableLogMs = nowMs
            wsSessionLogger.warn {
                val suffix = if (suppressed > 0L) " (suppressed=$suppressed)" else ""
                "${message()}$suffix"
            }
        } else {
            suppressedUnroutable += 1L
        }
    }

    try {
        while (true) {
            val frame = session.receive() ?: break
            val receivedAtMs = hub.clock.now().toEpochMilliseconds()
            receivingSession.lastActivityEpochMillis = receivedAtMs
            when (frame) {
                EnvironmentFrame.Ping, EnvironmentFrame.Pong -> continue

                is EnvironmentFrame.Binary -> {
                    val decoded = acpAssembler.accept(frame.data, frame.fin) ?: continue
                    when (decoded) {
                        is AcpBinaryFrameDecodeResult.Unroutable -> logUnroutable(receivedAtMs) {
                            "Dropping unroutable ACP binary frame from '${receivingSession.environmentId}' " +
                                "generation=${receivingSession.generation.value}: kind=${decoded.kind} " +
                                "reason=${decoded.reason} wireBytes=${decoded.wireBytes}"
                        }

                        is AcpBinaryFrameDecodeResult.RoutedError -> {
                            val bridge = hub.findLiveAcpBridge(
                                receivingSession,
                                decoded.route.generation,
                                decoded.route.bridgeId,
                            ) ?: continue
                            val cause = if (decoded.kind == AcpBinaryFrameErrorKind.PayloadTooLarge) {
                                AcpBridgeCloseCause.OversizedChunk
                            } else {
                                AcpBridgeCloseCause.MalformedBinaryFrame(decoded.kind)
                            }
                            bridge.end(cause)
                        }

                        is AcpBinaryFrameDecodeResult.Valid -> {
                            val binFrame = decoded.frame
                            val bridge = hub.findLiveAcpBridge(
                                receivingSession,
                                binFrame.generation,
                                binFrame.bridgeId,
                            ) ?: continue
                            val rawBytes = when (binFrame.encoding) {
                                AcpBinaryEncoding.Identity -> binFrame.payload
                                AcpBinaryEncoding.Zlib -> {
                                    val inflated = try {
                                        decompressBlockSuspending(
                                            input = binFrame.payload,
                                            format = ZlibFormat.Zlib,
                                            maxOutputBytes = AcpStreamMaxChunkBytes,
                                        )
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: BlockCodecException) {
                                        val cause = if (failure.kind == BlockCodecErrorKind.OutputLimitExceeded) {
                                            AcpBridgeCloseCause.OversizedChunk
                                        } else {
                                            AcpBridgeCloseCause.InvalidCompressedChunk(failure.kind.toString())
                                        }
                                        bridge.end(cause)
                                        continue
                                    }
                                    if (inflated.isEmpty()) {
                                        bridge.end(AcpBridgeCloseCause.EmptyChunk)
                                        continue
                                    }
                                    inflated
                                }
                            }
                            hub.acceptAcpChunk(receivingSession, binFrame.generation, binFrame.bridgeId, rawBytes)
                        }
                    }
                    continue
                }

                is EnvironmentFrame.Text -> {
                    if (acpAssembler.hasPendingFragments) {
                        logUnroutable(receivedAtMs) {
                            "Resetting incomplete ACP binary fragments before text frame from " +
                                "'${receivingSession.environmentId}' generation=${receivingSession.generation.value}"
                        }
                        acpAssembler.reset()
                    }
                }

                else -> continue
            }

            val controlFrame = try {
                EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(frame.data.decodeToString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                wsSessionLogger.warn {
                    "Ignoring malformed control frame from '${receivingSession.environmentId}' " +
                        "generation=${receivingSession.generation.value}: ${describeEnvironmentFrameFailure(failure)}"
                }
                continue
            }

            when (controlFrame) {
                is EnvironmentControlFrame.Heartbeat -> {
                    val isCurrent = synchronized(hub.stateLock) {
                        !receivingSession.closed &&
                            hub.liveSessions[receivingSession.environmentId] === receivingSession &&
                            controlFrame.generation == receivingSession.generation
                    }
                    if (!isCurrent) {
                        wsSessionLogger.warn {
                            "Dropping stale Heartbeat from '${receivingSession.environmentId}' " +
                                "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                        }
                        continue
                    }
                    hub.inventory.updateLiveHeartbeatInMemory(receivingSession.environmentId, receivingSession.generation, receivedAtMs)
                    if (receivedAtMs - persistedAt >= DbHeartbeatPersistMinIntervalMillis) {
                        persistedAt = receivedAtMs
                        val heartbeatInstant = Instant.fromEpochMilliseconds(receivedAtMs)
                        launch(hub.store.ioDispatcher) {
                            try {
                                if (!hub.store.updateEnvironmentHeartbeat(
                                        receivingSession.environmentId, heartbeatInstant, receivingSession.generation,
                                    )
                                ) {
                                    hub.detachSession(receivingSession, DisconnectReason.GenerationSuperseded)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                wsSessionLogger.warn(hub.diagnostics.forLog(failure)) {
                                    "Could not persist heartbeat for '${receivingSession.environmentId}' " +
                                        "generation=${receivingSession.generation.value}."
                                }
                            }
                        }
                    }
                }

                is EnvironmentControlFrame.AgentDraining -> {
                    val isCurrent = synchronized(hub.stateLock) {
                        !receivingSession.closed &&
                            hub.liveSessions[receivingSession.environmentId] === receivingSession &&
                            controlFrame.generation == receivingSession.generation
                    }
                    if (!isCurrent) {
                        wsSessionLogger.warn {
                            "Dropping stale AgentDraining from '${receivingSession.environmentId}' " +
                                "frameGen=${controlFrame.generation} activeGen=${receivingSession.generation}"
                        }
                        continue
                    }
                    val reason = controlFrame.reason?.takeIf(String::isNotBlank)
                        ?.let { "Agent is draining: ${it.protectEnvironmentDiagnostic().boundDiagnostic()}" }
                    wsSessionLogger.info {
                        "Environment '${receivingSession.environmentId}' generation=${receivingSession.generation} " +
                            "${reason?.singleLineDiagnostic() ?: "is draining."}"
                    }
                    hub.detachSession(receivingSession, DisconnectReason.AgentDraining, reason)
                    break
                }

                is EnvironmentControlFrame.CallResult -> {
                    handleIncomingCallResult(hub, receivingSession, controlFrame)
                }

                is EnvironmentControlFrame.McpStdioStatePush -> if (controlFrame.generation == receivingSession.generation) {
                    hub.onStdioState(receivingSession.environmentId, controlFrame)
                }
                is EnvironmentControlFrame.AcpBridgeStatePush -> hub.acceptAcpState(receivingSession, controlFrame)

                is EnvironmentControlFrame.AgentHello,
                is EnvironmentControlFrame.BackendWelcome,
                is EnvironmentControlFrame.HandshakeRejected,
                is EnvironmentControlFrame.DispatchCall,
                is EnvironmentControlFrame.CancelCall,
                is EnvironmentControlFrame.McpStdioConfigSync,
                is EnvironmentControlFrame.AcpBridgeOpen,
                is EnvironmentControlFrame.AcpBridgeClose,
                is EnvironmentControlFrame.AcpBridgeAck,
                -> wsSessionLogger.warn {
                    "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                        "from '${receivingSession.environmentId}' generation=${receivingSession.generation}"
                }
            }
        }
    } finally {
        acpAssembler.reset()
    }
}

internal enum class CallResultDropReason(val wireName: String) {
    SessionInactive("session_inactive"),
    GenerationMismatch("generation_mismatch"),
    NoPendingCall("no_pending_call"),
    HandleMismatch("handle_mismatch"),
}

internal sealed interface CallResultResolution {
    data class Accepted(
        val handle: PendingCallHandle,
        val activeGeneration: ConnectionGeneration,
    ) : CallResultResolution

    data class Dropped(
        val reason: CallResultDropReason,
        val activeGeneration: ConnectionGeneration?,
    ) : CallResultResolution
}

internal fun resolveCallResult(
    hub: EnvironmentChannel,
    receivingSession: LiveAgentSession,
    controlFrame: EnvironmentControlFrame.CallResult,
): CallResultResolution = synchronized(hub.stateLock) {
    val liveSession = hub.liveSessions[receivingSession.environmentId]
    val activeGeneration = liveSession?.takeIf { !it.closed }?.generation
    if (receivingSession.closed || liveSession !== receivingSession) {
        return@synchronized CallResultResolution.Dropped(
            reason = CallResultDropReason.SessionInactive,
            activeGeneration = activeGeneration,
        )
    }
    if (controlFrame.generation != receivingSession.generation) {
        return@synchronized CallResultResolution.Dropped(
            reason = CallResultDropReason.GenerationMismatch,
            activeGeneration = receivingSession.generation,
        )
    }
    val handle = receivingSession.pendingCalls[controlFrame.callId]
        ?: return@synchronized CallResultResolution.Dropped(
            reason = CallResultDropReason.NoPendingCall,
            activeGeneration = receivingSession.generation,
        )
    if (handle.ownerSession !== receivingSession || handle.generation != controlFrame.generation) {
        return@synchronized CallResultResolution.Dropped(
            reason = CallResultDropReason.HandleMismatch,
            activeGeneration = receivingSession.generation,
        )
    }
    receivingSession.pendingCalls.remove(controlFrame.callId)
    CallResultResolution.Accepted(
        handle = handle,
        activeGeneration = receivingSession.generation,
    )
}

internal fun handleIncomingCallResult(
    hub: EnvironmentChannel,
    receivingSession: LiveAgentSession,
    controlFrame: EnvironmentControlFrame.CallResult,
): CallResultResolution {
    val resolution = resolveCallResult(hub, receivingSession, controlFrame)
    when (resolution) {
        is CallResultResolution.Dropped -> {
            hub.logCallResultDropWarn(wsSessionLogger) {
                "Dropping CallResult: reason=${resolution.reason.wireName} " +
                    "outcomeType=${controlFrame.outcome.diagnosticTypeName()} " +
                    "callId=${controlFrame.callId.safeDiagnosticId()} " +
                    "frameGen=${controlFrame.generation.value} " +
                    "activeGen=${resolution.activeGeneration?.value ?: "none"} " +
                    "env='${receivingSession.environmentId.safeDiagnosticId()}'"
            }
        }
        is CallResultResolution.Accepted -> {
            val terminalState = outcomeToRemoteCallState(controlFrame.outcome)
            val firstCompletion = resolution.handle.deferred.complete(terminalState)
            hub.logCallLifecycleDebug(wsSessionLogger) {
                "Accepted CallResult: env='${receivingSession.environmentId.safeDiagnosticId()}' " +
                    "generation=${resolution.activeGeneration.value} " +
                    "callId=${controlFrame.callId.safeDiagnosticId()} " +
                    "removalReason=call_result outcomeType=${controlFrame.outcome.diagnosticTypeName()} " +
                    "firstCompletion=$firstCompletion"
            }
        }
    }
    return resolution
}

internal fun outcomeToRemoteCallState(outcome: EnvironmentCallOutcome): RemoteCallState = when (outcome) {
    is EnvironmentCallOutcome.Succeeded -> RemoteCallState.Succeeded(outcome.result)
    is EnvironmentCallOutcome.ToolError -> RemoteCallState.FailedToolError(
        outcome.message.protectEnvironmentDiagnostic(),
        outcome.code?.protectEnvironmentDiagnostic(),
    )
    is EnvironmentCallOutcome.Cancelled -> RemoteCallState.CancelledByBackend(outcome.reason?.protectEnvironmentDiagnostic())
}

internal suspend fun EnvironmentChannel.closeLiveSession(
    live: LiveAgentSession,
    closeReason: EnvironmentClose,
) {
    live.closed = true
    live.outgoing.close()
    try {
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            live.wsSession.close(closeReason)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        wsSessionLogger.debug(diagnostics.forLog(failure)) {
            "Could not send WebSocket close to '${live.environmentId}' generation=${live.generation.value}."
        }
    }
    live.sessionJob?.cancel(CancellationException("Environment session closed (${closeReason.message})"))
}

private suspend fun EnvironmentChannel.sendHandshakeRejection(
    session: EnvironmentFrameSession,
    code: HandshakeErrorCode,
    message: String,
) {
    wsSessionLogger.debug { "Rejecting environment handshake (${code.name}): ${message.singleLineDiagnostic()}" }
    try {
        val frame: EnvironmentControlFrame = EnvironmentControlFrame.HandshakeRejected(code = code, message = message)
        session.sendControl(frame)
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            session.close(EnvironmentClose(1008, code.name))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        wsSessionLogger.debug(diagnostics.forLog(failure)) { "Could not send environment handshake rejection (${code.name})." }
    }
}

internal fun mismatchedAgentHelloProtocolVersion(
    rawText: String,
    expectedProtocolVersion: String,
): String? {
    if (rawText.length > MaxAgentHelloPrecheckChars) return null
    val body = try {
        EnvironmentControlJson.parseToJsonElement(rawText) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    val frameType = (body["frame_type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (frameType != "agent_hello") return null
    val version = body["protocolVersion"] as? JsonPrimitive ?: return null
    return when {
        version.isString -> version.content.takeIf { it != expectedProtocolVersion }
        version.intOrNull != null -> version.content
        else -> null
    }
}

private fun unsupportedProtocolMessage(actual: String, expected: String): String =
    "Unsupported EnvironmentControlProtocol version ${actual.protectEnvironmentDiagnostic().boundDiagnostic(64)}; expected $expected."

private fun handshakeRejectionMessage(
    code: HandshakeErrorCode,
    hello: EnvironmentControlFrame.AgentHello,
    backendInstanceId: BackendInstanceId,
    expectedProtocolVersion: String,
): String = when (code) {
    HandshakeErrorCode.UNSUPPORTED_PROTOCOL ->
        unsupportedProtocolMessage(hello.protocolVersion, expectedProtocolVersion)
    HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH ->
        "BackendInstanceId mismatch: expected '${hello.expectedBackendInstanceId}', actual '$backendInstanceId'."
    HandshakeErrorCode.UNAUTHORIZED ->
        "EnvironmentAgent credential is unauthorized or revoked."
    HandshakeErrorCode.ROLE_FORBIDDEN ->
        "Authenticated token role is not permitted on /agent/v1/connect."
    HandshakeErrorCode.ENVIRONMENT_REVOKED ->
        "Environment '${hello.environmentId}' has been revoked."
    HandshakeErrorCode.ENVIRONMENT_MISMATCH ->
        "Token is not bound to requested environment '${hello.environmentId}'."
    HandshakeErrorCode.INVALID_HELLO ->
        "Invalid agent_hello payload (displayName, hostname, and kodexHome must be valid)."
}
