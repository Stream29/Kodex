@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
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
import io.github.stream29.kodex.env.protocol.MaxConnectionTerminalPulls
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.validateAgentHandshake
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.ComparableTimeMark
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
internal const val CloseHandshakeTimeoutMillis: Long = 500L

internal enum class ControlEnqueueResult {
    Enqueued,
    NeedSpace,
    Closed,
}

internal sealed interface OutboundWsItem {
    data class Control(
        val frame: EnvironmentControlFrame,
        val settled: CompletableDeferred<Unit>? = null,
    ) : OutboundWsItem
}

/**
 * Single-writer outbound queue for one [LiveAgentSession]:
 * - Independent coalescing heartbeat slot (never blocks, never consumes queue slots).
 * - Bounded byte-budget `controlOutgoing` queue (FIFO ordering for config sync, dispatches, cancels, local ACP frames).
 * - Priority coalescing `AcpAck` slot for monotonic [EnvironmentControlFrame.AcpLocalEventAck] credits.
 */
internal class AgentSessionOutgoing(
    private val generation: ConnectionGeneration,
    controlMaxBytes: Long = DefaultControlOutgoingMaxBytes,
) {
    private enum class OutboundLane {
        Control,
        AcpAck,
        PullRequest,
    }

    private data class QueuedItem<T>(
        val value: T,
        val bytes: Long,
        val settled: CompletableDeferred<Unit>? = null,
    )

    private class BoundedLane<T>(val maxFrames: Int, val maxBytes: Long) {
        val queue = ArrayDeque<QueuedItem<T>>()
        val waiters = ArrayDeque<CompletableDeferred<Unit>>()
        var bytes: Long = 0L

        fun hasCapacity(frameBytes: Long): Boolean =
            queue.isEmpty() || (queue.size < maxFrames && bytes + frameBytes <= maxBytes)

        fun push(value: T, frameBytes: Long, settled: CompletableDeferred<Unit>? = null) {
            queue.addLast(QueuedItem(value, frameBytes, settled))
            bytes += frameBytes
        }

        fun popItem(): QueuedItem<T> {
            val item = queue.removeFirst()
            bytes -= item.bytes
            return item
        }

        fun pop(): T = popItem().value

        fun removeMatching(
            predicate: (T) -> Boolean,
            onRemoved: ((QueuedItem<T>) -> Unit)? = null,
        ): Long {
            var reclaimed = 0L
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (predicate(item.value)) {
                    reclaimed += item.bytes
                    onRemoved?.invoke(item)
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
    private val pullRequests = BoundedLane<EnvironmentControlFrame.DispatchCall>(MaxConnectionTerminalPulls, MaxConnectionTerminalPulls * 1_024L)
    private data class LocalAcpAckKey(val callId: ExecutionCallId, val attachmentGeneration: Long)
    private val pendingAcpLocalAcks = LinkedHashMap<LocalAcpAckKey, Pair<AcpCallIdentity, Long>>()
    private var consecutiveAcpAckWrites: Int = 0
    private var closed: Boolean = false

    fun requestHeartbeat(timestampEpochMillis: Long) {
        heartbeatTimestampEpochMillis.set(timestampEpochMillis)
        heartbeatPending.set(true)
        writerWakeup.trySend(Unit)
    }

    fun enqueueAcpClose(bridgeId: String): Boolean {
        val frame = EnvironmentControlFrame.AcpBridgeClose(generation, bridgeId)
        return enqueuePriorityControl(frame)
    }

    suspend fun awaitControlCapacity(frameBytes: Long): Boolean = awaitLaneCapacity(control, frameBytes)

    fun tryEnqueueControl(
        frame: EnvironmentControlFrame,
        frameBytes: Long = estimateControlFrameBytes(frame),
        settled: CompletableDeferred<Unit>? = null,
    ): ControlEnqueueResult {
        val result = synchronized(lock) {
            if (closed) return ControlEnqueueResult.Closed
            if (!control.hasCapacity(frameBytes)) return ControlEnqueueResult.NeedSpace
            control.push(frame, frameBytes, settled)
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
        val settledItems = mutableListOf<CompletableDeferred<Unit>>()
        val waiters = synchronized(lock) {
            if (closed) return false
            val reclaimed = control.removeMatching(
                predicate = { it is EnvironmentControlFrame.McpStdioConfigSync },
                onRemoved = { it.settled?.let(settledItems::add) },
            )
            control.push(frame, frameBytes)
            if (reclaimed > 0L) control.drainWaiters() else emptyList()
        }
        settledItems.forEach { it.complete(Unit) }
        waiters.forEach { it.complete(Unit) }
        writerWakeup.trySend(Unit)
        return true
    }

    fun enqueuePriorityControl(frame: EnvironmentControlFrame): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        synchronized(lock) {
            if (closed) return false
            control.push(frame, frameBytes)
        }
        writerWakeup.trySend(Unit)
        return true
    }

    private fun removeUnsentControl(predicate: (EnvironmentControlFrame) -> Boolean): Boolean {
        val settledItems = mutableListOf<CompletableDeferred<Unit>>()
        val waiters = synchronized(lock) {
            val reclaimed = control.removeMatching(
                predicate = predicate,
                onRemoved = { it.settled?.let(settledItems::add) },
            )
            if (reclaimed > 0L) control.drainWaiters() else return false
        }
        settledItems.forEach { it.complete(Unit) }
        waiters.forEach { it.complete(Unit) }
        return true
    }

    fun enqueueAcpLocalAck(call: AcpCallIdentity, attachmentGeneration: Long, ackedChunks: Long): Boolean {
        require(attachmentGeneration > 0L && ackedChunks > 0L) {
            "ACP local ack attachmentGeneration and ackedChunks must be positive."
        }
        val key = LocalAcpAckKey(call.callId, attachmentGeneration)
        synchronized(lock) {
            if (closed) return false
            val existing = pendingAcpLocalAcks[key]
            if (existing != null && existing.first != call) return false
            if (existing != null && ackedChunks <= existing.second) return true
            pendingAcpLocalAcks[key] = call to ackedChunks
        }
        writerWakeup.trySend(Unit)
        return true
    }

    fun tryEnqueueLowPriorityPull(
        frame: EnvironmentControlFrame.DispatchCall,
        frameBytes: Long = estimateControlFrameBytes(frame),
        settled: CompletableDeferred<Unit>? = null,
    ): ControlEnqueueResult {
        val result = synchronized(lock) {
            if (closed) return ControlEnqueueResult.Closed
            if (!pullRequests.hasCapacity(frameBytes)) return ControlEnqueueResult.NeedSpace
            pullRequests.push(frame, frameBytes, settled)
            ControlEnqueueResult.Enqueued
        }
        writerWakeup.trySend(Unit)
        return result
    }

    fun removeUnsentDispatch(callId: ExecutionCallId): Boolean {
        val settledItems = mutableListOf<CompletableDeferred<Unit>>()
        val waiters = synchronized(lock) {
            val reclaimedControl = control.removeMatching(
                predicate = { (it as? EnvironmentControlFrame.DispatchCall)?.callId == callId },
                onRemoved = { it.settled?.let(settledItems::add) },
            )
            val reclaimedPull = pullRequests.removeMatching(
                predicate = { it.callId == callId },
                onRemoved = { it.settled?.let(settledItems::add) },
            )
            if (reclaimedControl > 0L) control.drainWaiters()
            else if (reclaimedPull > 0L) emptyList()
            else return false
        }
        settledItems.forEach { it.complete(Unit) }
        waiters.forEach { it.complete(Unit) }
        return true
    }

    fun removeUnsentAcpAcquire(callId: ExecutionCallId): Boolean =
        removeUnsentControl { (it as? EnvironmentControlFrame.AcpLocalAcquire)?.target?.call?.callId == callId }

    fun removeUnsentAcpProbe(probeId: String): Boolean =
        removeUnsentControl { (it as? EnvironmentControlFrame.AcpLocalProbe)?.probeId == probeId }

    fun removeUnsentAcpCallFrames(callId: ExecutionCallId): Boolean =
        removeUnsentControl { frame ->
            when (frame) {
                is EnvironmentControlFrame.AcpLocalPromptStageChunk -> frame.call.callId == callId
                is EnvironmentControlFrame.AcpLocalPromptAuthorize -> frame.authorization.binding.call.callId == callId
                is EnvironmentControlFrame.AcpLocalConfigWrite -> frame.binding.call.callId == callId
                else -> false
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
                    val hasAck = pendingAcpLocalAcks.isNotEmpty()
                    val hasPull = pullRequests.queue.isNotEmpty()
                    val lane = when {
                        !hasControl && !hasAck && !hasPull -> null
                        hasAck && (!hasControl || consecutiveAcpAckWrites == 0) -> OutboundLane.AcpAck
                        hasControl -> OutboundLane.Control
                        hasAck -> OutboundLane.AcpAck
                        else -> OutboundLane.PullRequest
                    }
                    when (lane) {
                        OutboundLane.AcpAck -> {
                            val iterator = pendingAcpLocalAcks.entries.iterator()
                            val entry = iterator.next()
                            iterator.remove()
                            popped = OutboundWsItem.Control(
                                EnvironmentControlFrame.AcpLocalEventAck(
                                    call = entry.value.first,
                                    attachmentGeneration = entry.key.attachmentGeneration,
                                    ackedChunks = entry.value.second,
                                ),
                            )
                            consecutiveAcpAckWrites = if (hasControl) consecutiveAcpAckWrites + 1 else 0
                        }
                        OutboundLane.Control -> {
                            val item = control.popItem()
                            popped = OutboundWsItem.Control(item.value, item.settled)
                            consecutiveAcpAckWrites = 0
                            waiters = control.drainWaiters()
                        }
                        OutboundLane.PullRequest -> {
                            val item = pullRequests.popItem()
                            popped = OutboundWsItem.Control(item.value, item.settled)
                            consecutiveAcpAckWrites = 0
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
        val settledItems = mutableListOf<CompletableDeferred<Unit>>()
        val allWaiters = synchronized(lock) {
            closed = true
            heartbeatPending.set(false)
            pendingAcpLocalAcks.clear()
            consecutiveAcpAckWrites = 0
            for (item in control.queue) {
                (item.value as? EnvironmentControlFrame.DispatchCall)?.let { unsentCallIds += it.callId }
                item.settled?.let(settledItems::add)
            }
            for (item in pullRequests.queue) {
                unsentCallIds += item.value.callId
                item.settled?.let(settledItems::add)
            }
            control.clear() + pullRequests.clear()
        }
        settledItems.forEach { it.complete(Unit) }
        allWaiters.forEach { it.complete(Unit) }
        writerWakeup.close()
        return unsentCallIds
    }

    fun close() {
        closeAndCollectUnsentCallIds()
    }

    internal fun pollControlForTest(): EnvironmentControlFrame? {
        val (item, waiters) = synchronized(lock) {
            if (control.queue.isEmpty()) return null
            control.popItem() to control.drainWaiters()
        }
        item.settled?.complete(Unit)
        waiters.forEach { it.complete(Unit) }
        return item.value
    }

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
            is EnvironmentOperation.ReadTerminalOutput -> 512L
            is EnvironmentOperation.McpCallTool -> op.arguments.toString().length.toLong()
            else -> 256L
        }
        (opBytes + envBytes + 256L).coerceAtLeast(256L)
    }
    is EnvironmentControlFrame.McpStdioConfigSync ->
        (frame.servers.entries.sumOf { (k, v) -> k.length.toLong() + v.command.length.toLong() + 32L } + 128L)
            .coerceAtLeast(256L)
    is EnvironmentControlFrame.AcpLocalProbe ->
        (frame.command.encodeToByteArray().size.toLong() +
            frame.args.sumOf { it.encodeToByteArray().size.toLong() + 4L } +
            frame.cwd.encodeToByteArray().size.toLong() + 256L)
            .coerceAtLeast(256L)
    is EnvironmentControlFrame.AcpLocalAcquire -> {
        val target = frame.target
        val modeBytes = when (val mode = frame.mode) {
            is AcpLocalAcquireMode.Reuse -> mode.externalSessionId.encodeToByteArray().size.toLong() + 64L
            is AcpLocalAcquireMode.Open ->
                (mode.externalSessionId?.encodeToByteArray()?.size?.toLong() ?: 0L) +
                    (mode.newSessionHistory?.encodeToByteArray()?.size?.toLong() ?: 0L) +
                    mode.environment.estimatedEnvBytes() + 128L
        }
        val targetBytes = target.call.cwd.encodeToByteArray().size.toLong() +
            target.command.encodeToByteArray().size.toLong() +
            target.args.sumOf { it.encodeToByteArray().size.toLong() + 4L } +
            (target.systemPromptAppend?.encodeToByteArray()?.size?.toLong() ?: 0L) + 256L
        (targetBytes + modeBytes).coerceAtLeast(256L)
    }
    is EnvironmentControlFrame.AcpLocalPromptStageChunk ->
        (frame.payloadBase64.length.toLong() + 256L).coerceAtLeast(256L)
    is EnvironmentControlFrame.AcpLocalEventChunk ->
        (frame.payloadBase64.length.toLong() + 256L).coerceAtLeast(256L)
    is EnvironmentControlFrame.AcpLocalConfigWrite ->
        (frame.configId.encodeToByteArray().size.toLong() + frame.value.encodeToByteArray().size.toLong() + 256L)
            .coerceAtLeast(256L)
    else -> 256L
}

internal class PendingAcpAcquire(
    val ownerSession: LiveAgentSession,
    val call: AcpCallIdentity,
    val deferred: CompletableDeferred<AcpLocalAcquireOutcome> = CompletableDeferred(),
)

internal class PendingAcpProbe(
    val ownerSession: LiveAgentSession,
    val probeId: String,
    val deferred: CompletableDeferred<AcpLocalProbeOutcome> = CompletableDeferred(),
)

internal class LocalAcpCallHandle(
    val ownerSession: LiveAgentSession,
    val binding: AcpCallBinding,
    val events: Channel<EnvironmentControlFrame.AcpLocalEventChunk> = Channel(AcpStreamCreditWindowChunks),
) {
    val stageWaiters: MutableMap<String, CompletableDeferred<AcpLocalStageOutcome>> = mutableMapOf()
    val cancelWaiters: MutableMap<Int, CompletableDeferred<AcpLocalCancelStatus>> = mutableMapOf()
    val configWaiters: MutableMap<String, CompletableDeferred<AcpLocalConfigOutcome>> = mutableMapOf()
}

internal enum class SessionPhase { Staging, Publishing, Live, Closed }

public class LiveAgentSession internal constructor(
    public val environmentId: EnvironmentId,
    internal val tokenId: String,
    public val generation: ConnectionGeneration,
    internal val kodexHome: String,
    internal val wsSession: EnvironmentFrameSession,
    public val envOwner: ResourceOwner,
    internal val outgoing: AgentSessionOutgoing = AgentSessionOutgoing(generation),
    @Volatile internal var lastActivityMark: ComparableTimeMark = TimeSource.Monotonic.markNow(),
    @Volatile internal var sessionJob: Job? = null,
    @Volatile internal var phase: SessionPhase = SessionPhase.Live,
) {
    internal val closed: Boolean get() = phase == SessionPhase.Closed
    public val isClosed: Boolean get() = phase == SessionPhase.Closed
    internal val socketCloseDone = CompletableDeferred<Unit>()
    @Volatile internal var disconnect: EnvironmentDisconnect? = null
    public fun owner(replicaId: String): EnvironmentOwner = EnvironmentOwner(generation, replicaId, kodexHome, envOwner)
    // Accessed only under the hub state lock.
    internal val admittingRelayKeys: MutableSet<String> = mutableSetOf()
    internal val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    internal val acpAcquires: MutableMap<ExecutionCallId, PendingAcpAcquire> = mutableMapOf()
    internal val acpProbes: MutableMap<String, PendingAcpProbe> = mutableMapOf()
    internal val acpLocalCalls: MutableMap<ExecutionCallId, LocalAcpCallHandle> = mutableMapOf()
    internal val acpMonitorWakeup: Channel<Unit> = Channel(Channel.CONFLATED)
    private val inFlightPulls = AtomicInteger(0)

    internal fun tryAcquirePullSlot(maxConcurrent: Int): Boolean {
        while (true) {
            val current = inFlightPulls.get()
            if (current >= maxConcurrent) return false
            if (inFlightPulls.compareAndSet(current, current + 1)) return true
        }
    }

    internal fun releasePullSlot() {
        while (true) {
            val current = inFlightPulls.get()
            if (current <= 0) return
            if (inFlightPulls.compareAndSet(current, current - 1)) return
        }
    }
}

private const val DrainingMessage = "Backend is draining."
private const val PresealMessage = "Upgrade required."

private val EnvironmentChannel.isHandshakeOpen: Boolean
    get() = isAcceptingConnections && !isPresealed

private fun EnvironmentChannel.handshakeClosedMessage(): String =
    if (isPresealed && isAcceptingConnections) PresealMessage else DrainingMessage

private suspend fun EnvironmentChannel.readAgentHello(
    session: EnvironmentFrameSession,
    expectedProtocolVersion: String,
    reject: suspend (HandshakeErrorCode, String) -> Unit,
): EnvironmentControlFrame.AgentHello? {
    val firstRead = withTimeoutOrNull(HandshakeTimeoutMillis) {
        runCatching { session.receive() }.also { currentCoroutineContext().ensureActive() }
    }
    if (!isHandshakeOpen) return null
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
        reject(HandshakeErrorCode.INVALID_HELLO, reason)
        return null
    }
    val mismatchedVersion = mismatchedAgentHelloProtocolVersion(firstFrame.data.decodeToString(), expectedProtocolVersion)
    if (mismatchedVersion != null) {
        reject(
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            unsupportedProtocolMessage(mismatchedVersion, expectedProtocolVersion),
        )
        return null
    }
    val decodedFirst = try {
        EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(firstFrame.data.decodeToString())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        reject(HandshakeErrorCode.INVALID_HELLO, "Malformed agent_hello frame: ${describeEnvironmentFrameFailure(failure)}")
        return null
    }
    val hello = decodedFirst as? EnvironmentControlFrame.AgentHello
    if (hello == null) {
        reject(HandshakeErrorCode.INVALID_HELLO, "Expected agent_hello as initial frame, got ${decodedFirst::class.simpleName}.")
    }
    return hello
}

internal suspend fun LiveAgentSession.claimOwner(
    claim: suspend () -> Boolean, release: suspend (LiveAgentSession) -> Unit,
): Boolean = try {
    claim()
} finally {
    // Detach may have released before the in-flight claim took effect.
    if (closed) withContext(NonCancellable) { release(this@claimOwner) }
}

private const val HandshakeWelcomeSendTimeoutMillis = 2_000L
private const val HandshakeOwnerClaimTimeoutMillis = 2_000L
private const val HandshakeRemoteCommitGraceMillis = 4_500L
internal const val HandshakeDistributedLockTtlMillis = 10_000L
internal const val HandshakeDistributedLockRenewTtlMillis = 15_000L
internal const val HandshakeLockRevokeGraceMillis = 2_000L
internal const val HandshakePgMaxCommitWindowMillis = 5_000L
internal const val HandshakePgLockWaitTimeoutMillis = 2_000L
internal const val HandshakeDoubleUnknownPollIntervalMillis = 100L
internal const val HandshakeDoubleUnknownMaxReconcileMillis = 15_000L
internal const val HandshakeBackgroundFenceReconcilePollMillis = 1_000L

private enum class TriBoolResult {
    True,
    False,
    Unavailable,
}

private sealed interface RedisOwnerReadResult {
    data class Found(val owner: EnvironmentOwner) : RedisOwnerReadResult
    data object Absent : RedisOwnerReadResult
    data object Unavailable : RedisOwnerReadResult
}

private suspend fun EnvironmentChannel.readRedisOwnerAuthoritatively(
    environmentId: EnvironmentId,
): RedisOwnerReadResult = try {
    withContext(NonCancellable) {
        var readOwner: EnvironmentOwner? = null
        val finished = withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            readOwner = owners.current(environmentId)
            true
        }
        when {
            finished == null -> RedisOwnerReadResult.Unavailable
            readOwner != null -> RedisOwnerReadResult.Found(checkNotNull(readOwner))
            else -> RedisOwnerReadResult.Absent
        }
    }
} catch (_: Exception) {
    RedisOwnerReadResult.Unavailable
}

private suspend fun EnvironmentChannel.checkHandshakeLockHeldAuthoritatively(
    environmentId: EnvironmentId,
    lockToken: String,
): TriBoolResult = try {
    withContext(NonCancellable) {
        when (withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            owners.isHandshakeLockHeld(environmentId, lockToken)
        }) {
            true -> TriBoolResult.True
            false -> TriBoolResult.False
            null -> TriBoolResult.Unavailable
        }
    }
} catch (_: Exception) {
    TriBoolResult.Unavailable
}

private suspend fun EnvironmentChannel.isHandshakeLockStillHeld(
    environmentId: EnvironmentId,
    lockToken: String,
): Boolean = checkHandshakeLockHeldAuthoritatively(environmentId, lockToken) == TriBoolResult.True

private suspend fun EnvironmentChannel.renewHandshakeLockBounded(
    environmentId: EnvironmentId,
    lockToken: String,
    ttlMillis: Long,
): Boolean = try {
    withContext(NonCancellable) {
        withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            owners.renewHandshakeLock(environmentId, lockToken, ttlMillis)
        } == true
    }
} catch (_: Exception) {
    false
}

private suspend fun EnvironmentChannel.abortHandshakeLockAuthoritatively(
    environmentId: EnvironmentId,
    lockToken: String,
    ttlMillis: Long,
): TriBoolResult = try {
    withContext(NonCancellable) {
        when (withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            owners.abortHandshakeLock(environmentId, lockToken, ttlMillis)
        }) {
            true -> TriBoolResult.True
            false -> TriBoolResult.False
            null -> TriBoolResult.Unavailable
        }
    }
} catch (failure: Exception) {
    wsSessionLogger.warn(diagnostics.forLog(failure)) {
        "Failed to abort handshake lock for '$environmentId'."
    }
    TriBoolResult.Unavailable
}

private suspend fun EnvironmentChannel.abortHandshakeLockBounded(
    environmentId: EnvironmentId,
    lockToken: String,
    ttlMillis: Long,
): Boolean = abortHandshakeLockAuthoritatively(environmentId, lockToken, ttlMillis) == TriBoolResult.True

private suspend fun EnvironmentChannel.releaseHandshakeLockAuthoritatively(
    environmentId: EnvironmentId,
    lockToken: String,
): TriBoolResult = try {
    withContext(NonCancellable) {
        when (withTimeoutOrNull(SessionCleanupTimeoutMillis) {
            owners.releaseHandshakeLock(environmentId, lockToken)
        }) {
            true -> TriBoolResult.True
            false -> TriBoolResult.False
            null -> TriBoolResult.Unavailable
        }
    }
} catch (failure: Exception) {
    wsSessionLogger.warn(diagnostics.forLog(failure)) {
        "Failed to release distributed handshake lock for '$environmentId'."
    }
    TriBoolResult.Unavailable
}

private suspend fun EnvironmentChannel.hasAnyHandshakeLockBounded(
    environmentId: EnvironmentId,
): Boolean = try {
    withContext(NonCancellable) {
        withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            owners.hasAnyHandshakeLock(environmentId)
        } == true
    }
} catch (_: Exception) {
    false
}

private suspend fun EnvironmentChannel.renewHandshakeLockForRollbackBounded(
    environmentId: EnvironmentId,
    lockToken: String,
    ttlMillis: Long,
): Boolean = try {
    withContext(NonCancellable) {
        withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
            owners.renewHandshakeLockForRollback(environmentId, lockToken, ttlMillis)
        } == true
    }
} catch (_: Exception) {
    false
}

private fun EnvironmentChannel.renewHandshakeLockSync(
    environmentId: EnvironmentId,
    lockToken: String,
    ttlMillis: Long,
): Boolean = try {
    runBlocking { renewHandshakeLockBounded(environmentId, lockToken, ttlMillis) }
} catch (_: Exception) {
    false
}

private suspend fun EnvironmentChannel.settleFencePgState(
    fence: EnvironmentChannel.UnconfirmedHandshakeFence,
    targetGen: ConnectionGeneration,
    expectedEnvOwner: ResourceOwner,
    lockHeldByUs: Boolean,
): Boolean {
    val envId = fence.environmentId
    val token = fence.lockToken
    val prevGen = fence.previousGeneration

    suspend fun inspectPgLockedSafe(): Boolean = try {
        val current = withContext(NonCancellable + store.ioDispatcher) {
            store.inspectHandshakeEnvironmentLocked(envId)
        }
        when {
            current == null -> true
            current.owner != expectedEnvOwner -> true
            current.currentGeneration == prevGen -> {
                if (lockHeldByUs && checkHandshakeLockHeldAuthoritatively(envId, token) != TriBoolResult.True) {
                    false
                } else {
                    val postRead = readRedisOwnerAuthoritatively(envId)
                    when (prevGen) {
                        null -> postRead === RedisOwnerReadResult.Absent
                        else -> postRead is RedisOwnerReadResult.Found && postRead.owner.generation == prevGen
                    }
                }
            }
            current.currentGeneration != null &&
                current.currentGeneration.value > targetGen.value -> {
                when (val redisOwner = readRedisOwnerAuthoritatively(envId)) {
                    is RedisOwnerReadResult.Found ->
                        redisOwner.owner.generation.value >= current.currentGeneration.value
                    RedisOwnerReadResult.Absent,
                    RedisOwnerReadResult.Unavailable -> false
                }
            }
            else -> false
        }
    } catch (failure: Exception) {
        wsSessionLogger.warn(diagnostics.forLog(failure)) {
            "Failed locked PG inspection during unconfirmed fence reconciliation for '$envId'."
        }
        false
    }

    if (!lockHeldByUs) {
        // NEVER mutate PG after losing exclusive distributed lock (`P1-5 C`);
        // only confirm if locked PG state is already restored, revoked, transferred, or superseded.
        if (inspectPgLockedSafe()) {
            fence.pgRollbackDone.set(true)
            return true
        }
        onEnvironmentUnsettled("environment_handshake_fence_lock_lost_pg_stranded")
        return false
    }

    // Re-refresh `aborted:<token>` lock immediately before mutating PG (`P1-5 C`).
    if (!renewHandshakeLockForRollbackBounded(envId, token, HandshakeDistributedLockTtlMillis)) {
        onEnvironmentUnsettled("environment_handshake_lock_lost_before_rollback")
        return false
    }
    val rolledBack = try {
        withContext(NonCancellable + store.ioDispatcher) {
            store.rollbackUnpublishedGeneration(
                environmentId = envId,
                expectedNewGeneration = targetGen,
                previousGeneration = prevGen,
            )
        }
    } catch (failure: Exception) {
        wsSessionLogger.warn(diagnostics.forLog(failure)) {
            "Failed PG rollback during unconfirmed fence reconciliation for '$envId'."
        }
        false
    }
    if (!rolledBack) {
        if (inspectPgLockedSafe()) {
            fence.pgRollbackDone.set(true)
            return true
        }
        onEnvironmentUnsettled("environment_handshake_fence_pg_rollback_unconfirmed")
        return false
    }

    // CAS hit: PG restored to `prevGen`. Verify lock STILL held AND Redis matches `prevGen`!
    if (checkHandshakeLockHeldAuthoritatively(envId, token) != TriBoolResult.True) {
        onEnvironmentUnsettled("environment_handshake_fence_pg_rollback_lock_lost")
        return false
    }
    val postRead = readRedisOwnerAuthoritatively(envId)
    val prevConfirmed = when (prevGen) {
        null -> postRead === RedisOwnerReadResult.Absent
        else -> postRead is RedisOwnerReadResult.Found && postRead.owner.generation == prevGen
    }
    if (!prevConfirmed) {
        onEnvironmentUnsettled("environment_handshake_fence_pg_rollback_prev_gen_unconfirmed")
        return false
    }
    fence.pgRollbackDone.set(true)
    return true
}

/**
 * Deterministically reconciles one persisted [EnvironmentChannel.UnconfirmedHandshakeFence]
 * completely independent of local `Publishing` slot lifetime (`P1-5 B/D2`).
 *
 * Removes [fence] ONLY after proving all three required facts for this exact `lockToken`:
 * 1. `token` can no longer commit a new Redis claim (`aborted:<token>` or authoritative `NotHeld`).
 * 2. Authoritative post-abort Redis owner & PG state settlement are complete.
 * 3. `releaseHandshakeLock` succeeded or `token` is authoritatively no longer held.
 */
internal suspend fun EnvironmentChannel.reconcileUnconfirmedFenceToken(
    fence: EnvironmentChannel.UnconfirmedHandshakeFence,
): Boolean = withContext(NonCancellable) {
    fence.reconcileMutex.withLock {
        if (!hasUnconfirmedFenceToken(fence.lockToken)) return@withLock true

        val envId = fence.environmentId
        val token = fence.lockToken

        // While the original handshake coroutine still actively owns this lock token, only attempt
        // to transition `active:<token>` -> `aborted:<token>` without racing PG rollback or release.
        if (isHandshakeLockActive(token)) {
            if (!fence.abortConfirmed.get()) {
                when (abortHandshakeLockAuthoritatively(envId, token, HandshakeDistributedLockRenewTtlMillis)) {
                    TriBoolResult.True -> {
                        fence.abortConfirmed.set(true)
                        sessions.markReservedLockAborted(token)
                    }
                    TriBoolResult.False -> {
                        if (checkHandshakeLockHeldAuthoritatively(envId, token) == TriBoolResult.False) {
                            fence.abortConfirmed.set(true)
                            fence.lockReleasedConfirmed.set(true)
                        }
                    }
                    TriBoolResult.Unavailable -> Unit
                }
            }
            return@withLock false
        }

        // Step 1: Confirm `token` cannot commit any new claim (`aborted:<token>` or authoritative NotHeld).
        val lockHeldByUs: Boolean
        if (!fence.abortConfirmed.get()) {
            when (abortHandshakeLockAuthoritatively(envId, token, HandshakeDistributedLockRenewTtlMillis)) {
                TriBoolResult.True -> {
                    fence.abortConfirmed.set(true)
                    lockHeldByUs = true
                }
                TriBoolResult.False -> {
                    when (checkHandshakeLockHeldAuthoritatively(envId, token)) {
                        TriBoolResult.False -> {
                            fence.abortConfirmed.set(true)
                            fence.lockReleasedConfirmed.set(true)
                            lockHeldByUs = false
                        }
                        TriBoolResult.True,
                        TriBoolResult.Unavailable -> return@withLock false
                    }
                }
                TriBoolResult.Unavailable -> return@withLock false
            }
        } else if (fence.lockReleasedConfirmed.get()) {
            lockHeldByUs = false
        } else if (fence.targetClaimConfirmedWithoutLive.get()) {
            // Monotonic Scheme B (`P1-5 B`): target claim was already authoritatively confirmed
            // without a live session; NEVER renew our aborted handshake lock or mutate PG.
            lockHeldByUs = false
        } else {
            if (renewHandshakeLockForRollbackBounded(envId, token, HandshakeDistributedLockRenewTtlMillis)) {
                lockHeldByUs = true
            } else {
                when (checkHandshakeLockHeldAuthoritatively(envId, token)) {
                    TriBoolResult.False -> {
                        fence.lockReleasedConfirmed.set(true)
                        lockHeldByUs = false
                    }
                    TriBoolResult.True -> lockHeldByUs = true
                    TriBoolResult.Unavailable -> return@withLock false
                }
            }
        }

        // Step 2 & 3: Authoritative post-abort Redis owner inspection + safe PG rollback/verification.
        val targetGen = fence.targetGeneration
        val targetOwner = fence.targetOwner
        val expectedEnvOwner = fence.expectedEnvOwner
        if (!fence.ownerCheckedPostAbort.get() || (fence.needsPgRollback && !fence.pgRollbackDone.get())) {
            suspend fun settleOrphanedCommittedTarget(
                confirmedTargetGen: ConnectionGeneration,
                confirmedExpectedOwner: ResourceOwner,
            ): Boolean {
                // Monotonic Scheme B (`P1-5 B`): once B was authoritatively confirmed in Redis without
                // a live session, NEVER delete `targetOwner` from Redis and NEVER roll back PG even if
                // B's Redis owner later expires to `Absent` or becomes temporarily unreadable.
                // Release our own aborted handshake lock (so fresh reconnect `n+2` is not deadlocked)
                // and keep this concrete token in `unconfirmedFenceTokens` until locked PG + Redis
                // prove revoked, owner changed, or a higher published generation.
                onEnvironmentUnsettled("environment_handshake_unconfirmed_fence_claimed_by_target_without_live")
                if (!fence.lockReleasedConfirmed.get()) {
                    when (releaseHandshakeLockAuthoritatively(envId, token)) {
                        TriBoolResult.True -> fence.lockReleasedConfirmed.set(true)
                        TriBoolResult.False -> {
                            if (checkHandshakeLockHeldAuthoritatively(envId, token) == TriBoolResult.False) {
                                fence.lockReleasedConfirmed.set(true)
                            }
                        }
                        TriBoolResult.Unavailable -> Unit
                    }
                }
                val supersededOrRetired = try {
                    val current = withContext(NonCancellable + store.ioDispatcher) {
                        store.inspectHandshakeEnvironmentLocked(envId)
                    }
                    when {
                        current == null -> true
                        current.owner != confirmedExpectedOwner -> true
                        current.currentGeneration != null &&
                            current.currentGeneration.value > confirmedTargetGen.value -> {
                            when (val freshRedis = readRedisOwnerAuthoritatively(envId)) {
                                is RedisOwnerReadResult.Found ->
                                    freshRedis.owner.generation.value >= current.currentGeneration.value
                                RedisOwnerReadResult.Absent,
                                RedisOwnerReadResult.Unavailable -> false
                            }
                        }
                        else -> false
                    }
                } catch (failure: Exception) {
                    wsSessionLogger.warn(diagnostics.forLog(failure)) {
                        "Failed locked PG check for orphaned committed target '$envId' generation=${confirmedTargetGen.value}."
                    }
                    false
                }
                if (!supersededOrRetired) {
                    return false
                }
                fence.ownerCheckedPostAbort.set(true)
                fence.pgRollbackDone.set(true)
                return true
            }

            if (targetGen == null || targetOwner == null || expectedEnvOwner == null) {
                fence.ownerCheckedPostAbort.set(true)
                if (!fence.needsPgRollback) {
                    fence.pgRollbackDone.set(true)
                }
            } else if (fence.targetClaimConfirmedWithoutLive.get()) {
                if (!settleOrphanedCommittedTarget(targetGen, expectedEnvOwner)) {
                    return@withLock false
                }
            } else {
                when (val redisOwner = readRedisOwnerAuthoritatively(envId)) {
                    RedisOwnerReadResult.Unavailable -> return@withLock false
                    is RedisOwnerReadResult.Found -> {
                        when {
                            redisOwner.owner == targetOwner -> {
                                // Target B actually won Redis; NEVER roll back PG and NEVER delete
                                // the unique Redis owner to clear the fence ledger (`P1-5 B`).
                                if (currentLiveSession(envId)?.generation == targetGen) {
                                    fence.ownerCheckedPostAbort.set(true)
                                    fence.pgRollbackDone.set(true)
                                } else {
                                    val promotion = fence.pendingPromotion
                                    val publishResult = if (promotion != null) {
                                        sessions.tryPromotePendingFenceLive(
                                            promotion = promotion,
                                            authoritativeRedisClaimConfirmed = true,
                                        )
                                    } else {
                                        null
                                    }
                                    if (publishResult != null) {
                                        val livePromotion = checkNotNull(promotion)
                                        if (publishResult.detachedPrevious != null) {
                                            settleDetachedSession(
                                                live = checkNotNull(publishResult.previous),
                                                detached = publishResult.detachedPrevious,
                                                reason = DisconnectReason.GenerationSuperseded,
                                                revokeAllEnvironmentCredentials = false,
                                            )
                                        }
                                        if (publishResult.fencedBeforeCommit || isPresealed) {
                                            onEnvironmentUnsettled("environment_handshake_late_claim_committed_after_fence")
                                        }
                                        onEnvironmentStateChanged()
                                        livePromotion.outcome.complete(livePromotion.session)
                                        fence.ownerCheckedPostAbort.set(true)
                                        fence.pgRollbackDone.set(true)
                                    } else {
                                        fence.targetClaimConfirmedWithoutLive.set(true)
                                        closePendingPromotion(promotion)
                                        if (!settleOrphanedCommittedTarget(targetGen, expectedEnvOwner)) {
                                            return@withLock false
                                        }
                                    }
                                }
                            }
                            redisOwner.owner.generation.value > targetGen.value -> {
                                closePendingPromotion(fence.pendingPromotion)
                                val supersededConfirmed = try {
                                    val current = withContext(NonCancellable + store.ioDispatcher) {
                                        store.inspectHandshakeEnvironmentLocked(envId)
                                    }
                                    when {
                                        current == null -> true
                                        current.owner != expectedEnvOwner -> true
                                        current.currentGeneration != null &&
                                            current.currentGeneration.value > targetGen.value ->
                                            redisOwner.owner.generation.value >= current.currentGeneration.value
                                        else -> false
                                    }
                                } catch (failure: Exception) {
                                    wsSessionLogger.warn(diagnostics.forLog(failure)) {
                                        "Failed locked PG supersession verification for '$envId' generation=${targetGen.value}."
                                    }
                                    false
                                }
                                if (!supersededConfirmed) return@withLock false
                                fence.ownerCheckedPostAbort.set(true)
                                fence.pgRollbackDone.set(true)
                            }
                            else -> {
                                closePendingPromotion(fence.pendingPromotion)
                                fence.ownerCheckedPostAbort.set(true)
                                if (fence.needsPgRollback && !fence.pgRollbackDone.get()) {
                                    val pgSettled = settleFencePgState(
                                        fence = fence,
                                        targetGen = targetGen,
                                        expectedEnvOwner = expectedEnvOwner,
                                        lockHeldByUs = lockHeldByUs,
                                    )
                                    if (!pgSettled) return@withLock false
                                }
                            }
                        }
                    }
                    RedisOwnerReadResult.Absent -> {
                        closePendingPromotion(fence.pendingPromotion)
                        fence.ownerCheckedPostAbort.set(true)
                        if (fence.needsPgRollback && !fence.pgRollbackDone.get()) {
                            val pgSettled = settleFencePgState(
                                fence = fence,
                                targetGen = targetGen,
                                expectedEnvOwner = expectedEnvOwner,
                                lockHeldByUs = lockHeldByUs,
                            )
                            if (!pgSettled) return@withLock false
                        }
                    }
                }
            }
        }

        // Step 4: Confirm lock release ONLY AFTER Steps 1 + 2 + 3 are all authoritatively complete.
        if (!fence.lockReleasedConfirmed.get()) {
            when (releaseHandshakeLockAuthoritatively(envId, token)) {
                TriBoolResult.True -> fence.lockReleasedConfirmed.set(true)
                TriBoolResult.False -> {
                    when (checkHandshakeLockHeldAuthoritatively(envId, token)) {
                        TriBoolResult.False -> fence.lockReleasedConfirmed.set(true)
                        TriBoolResult.True,
                        TriBoolResult.Unavailable -> {
                            onEnvironmentUnsettled("environment_handshake_lock_release_unconfirmed")
                            return@withLock false
                        }
                    }
                }
                TriBoolResult.Unavailable -> {
                    onEnvironmentUnsettled("environment_handshake_lock_release_unconfirmed")
                    return@withLock false
                }
            }
        }

        val allConfirmed = fence.abortConfirmed.get() &&
            fence.ownerCheckedPostAbort.get() &&
            (!fence.needsPgRollback || fence.pgRollbackDone.get()) &&
            fence.lockReleasedConfirmed.get()
        if (allConfirmed) {
            if (targetGen != null) {
                clearUnresolvedPublishReconciliation(envId, targetGen)
            }
            removeConfirmedFenceToken(token)
        }
        allConfirmed
    }
}

/**
 * Ensures one channel-scoped single-flight background reconciler runs for [fence] until all
 * authoritative fence steps complete or `closeAll()` cancels the channel scope (`P1-5 B/D2`).
 * Continuously renews the shared Redis handshake lock while unresolved so live cross-replica `A`
 * observes `hasAnyHandshakeLock == true` and never passively detaches past the 15s inline budget.
 */
internal fun EnvironmentChannel.ensureBackgroundFenceReconciler(
    fence: EnvironmentChannel.UnconfirmedHandshakeFence,
) {
    launchBackgroundFenceReconciler(fence.lockToken) {
        while (isActive && hasUnconfirmedFenceToken(fence.lockToken)) {
            try {
                if (!fence.lockReleasedConfirmed.get() && !fence.targetClaimConfirmedWithoutLive.get()) {
                    renewHandshakeLockForRollbackBounded(
                        fence.environmentId,
                        fence.lockToken,
                        HandshakeDistributedLockRenewTtlMillis,
                    )
                }
                if (reconcileUnconfirmedFenceToken(fence)) {
                    break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                wsSessionLogger.warn(diagnostics.forLog(failure)) {
                    "Unexpected error in background handshake fence reconciler for '${fence.environmentId}'."
                }
            }
            if (!hasUnconfirmedFenceToken(fence.lockToken)) break
            delay(backgroundFenceReconcilePollMillis)
        }
    }
}

/**
 * Invoked by pre-seal when draining active commit windows times out (`commit_window_drain_timeout`)
 * or while retrying `FailClosedPendingFence`, strictly BEFORE finalizing `PresealAdmissionPhase.Sealed`
 * (`P1-5 D2`).
 *
 * 1. Locally fences every currently reserved `Publishing` slot (`claimFencedBeforeSend = true`) and
 *    atomically aborts its Redis lock (`active:<token>` -> `aborted:<token>`), persisting any
 *    unconfirmed abort or unsettled reservation into process-level `unconfirmedFenceTokens`.
 * 2. ALWAYS traverses ALL persisted `unconfirmedFenceTokens` (even when `reservedPublishers` is
 *    empty and `activeCommitWindows == 0`) and removes a concrete token ONLY after proving:
 *    (a) no new claim possible, (b) authoritative post-abort owner + PG settlement, and
 *    (c) lock release confirmed / no longer held.
 * 3. Returns `true` ONLY when BOTH `reservedPublishers` and `unconfirmedFenceTokens` are empty and
 *    all entries were authoritatively confirmed.
 */
public suspend fun EnvironmentChannel.abortReservedHandshakeLocksAndAwaitGrace(
    graceMillis: Long = HandshakeLockRevokeGraceMillis,
): Boolean {
    val snapshot = sessions.snapshotReservedPublishers()
    var allAbortsConfirmed = true
    withContext(NonCancellable) {
        for (reserved in snapshot) {
            reserved.claimFencedBeforeSend.set(true)
        }
        for (reserved in snapshot) {
            val envId = reserved.session.environmentId
            val token = reserved.lockToken
            val abortResult = abortHandshakeLockAuthoritatively(
                envId,
                token,
                HandshakeDistributedLockRenewTtlMillis,
            )
            if (abortResult == TriBoolResult.True) {
                reserved.lockAbortedConfirmed.set(true)
            } else {
                allAbortsConfirmed = false
                onEnvironmentUnsettled("preseal_handshake_lock_abort_unconfirmed")
                registerUnconfirmedFenceToken(
                    environmentId = envId,
                    lockToken = token,
                    targetGeneration = reserved.session.generation,
                    previousGeneration = reserved.previousGeneration,
                    targetOwner = reserved.session.owner(replicaId),
                    expectedEnvOwner = reserved.session.envOwner,
                    needsPgRollback = true,
                    abortConfirmed = false,
                )
            }
        }
        if (snapshot.isNotEmpty() && graceMillis > 0L) {
            withTimeoutOrNull(graceMillis) {
                for (reserved in snapshot) {
                    reserved.settled.await()
                }
            }
        }
        for (reserved in snapshot) {
            if (!reserved.settled.isCompleted) {
                registerUnconfirmedFenceToken(
                    environmentId = reserved.session.environmentId,
                    lockToken = reserved.lockToken,
                    targetGeneration = reserved.session.generation,
                    previousGeneration = reserved.previousGeneration,
                    targetOwner = reserved.session.owner(replicaId),
                    expectedEnvOwner = reserved.session.envOwner,
                    needsPgRollback = true,
                    abortConfirmed = reserved.lockAbortedConfirmed.get(),
                )
            }
        }

        val unconfirmedSnapshot = snapshotUnconfirmedFenceTokens()
        for (fence in unconfirmedSnapshot) {
            val confirmed = reconcileUnconfirmedFenceToken(fence)
            if (!confirmed && !isHandshakeLockActive(fence.lockToken)) {
                ensureBackgroundFenceReconciler(fence)
            }
        }
    }
    val allSettled = snapshot.all { it.settled.isCompleted }
    if (!allSettled) {
        onEnvironmentUnsettled("preseal_reserved_publish_unsettled")
    }
    val remainingReserved = sessions.snapshotReservedPublishers()
    val remainingUnconfirmed = snapshotUnconfirmedFenceTokens()
    return allAbortsConfirmed &&
        allSettled &&
        remainingReserved.isEmpty() &&
        remainingUnconfirmed.isEmpty()
}

/** Compatibility alias delegating to two-state [abortReservedHandshakeLocksAndAwaitGrace]. */
public suspend fun EnvironmentChannel.revokeReservedHandshakeLocksAndAwaitGrace(
    graceMillis: Long = HandshakeLockRevokeGraceMillis,
): Boolean = abortReservedHandshakeLocksAndAwaitGrace(graceMillis = graceMillis)

/**
 * Keeps a parked live WebSocket open after foreground reconcile timeout until either:
 * 1. The background fence reconciler authoritatively reads `Found(targetOwner)` and promotes
 *    [promotion.session] to `Live` (returning the promoted [LiveAgentSession]), OR
 * 2. The background fence reconciler confirms non-owner / channel closes (`null`), OR
 * 3. [wsSession] physically disconnects (atomically marking [promotion] closed so Scheme B
 *    retains unresolved handoff responsibility without deleting the Redis owner) (`P1-5 B`).
 */
private suspend fun EnvironmentChannel.awaitPendingFencePromotion(
    wsSession: EnvironmentFrameSession,
    promotion: EnvironmentChannel.PendingLivePromotion,
): LiveAgentSession? = coroutineScope {
    val closeWatcher = launch {
        try {
            wsSession.awaitClose()
        } catch (_: Exception) {
            // Treat transport errors while parked as socket closure.
        } finally {
            closePendingPromotion(promotion)
        }
    }
    try {
        promotion.outcome.await()
    } catch (cancelled: CancellationException) {
        // Linearized with `tryPromotePendingFenceLive` under `stateLock`:
        // - If `Waiting`, atomically transitions to `Closed` and NEVER detaches or releases Redis B
        //   (forcing Scheme B retention).
        // - Returns `Promoted` ONLY after `promotion.session` is already genuinely published `Live`.
        if (closePendingPromotion(promotion) == EnvironmentChannel.PromotionState.Promoted) {
            withContext(NonCancellable) {
                detachSession(
                    promotion.session,
                    DisconnectReason.SocketClosed,
                    "Handshake cancelled after background fence promotion.",
                    requireCurrent = true,
                )
            }
        }
        throw cancelled
    } finally {
        closeWatcher.cancel()
    }
}

public suspend fun EnvironmentChannel.runAgentWebSocketSession(
    session: EnvironmentFrameSession,
    tokenContext: AuthenticatedTokenContext,
    expectedProtocolVersion: String,
    refreshStdioForHandshake: suspend (EnvironmentId, ResourceOwner) -> Unit,
    onHandshakeFinished: () -> Unit = {},
) {
    val parent = currentCoroutineContext()[Job]
    val handshake = sessions.beginHandshakeAdmission(parent) ?: return withContext(NonCancellable) {
        closeSocket(session, EnvironmentClose(1001, handshakeClosedMessage()))
    }
    val loopJob = Job(parent)
    var publishedSession: LiveAgentSession? = null
    var pendingDetachedPrevious: Pair<LiveAgentSession, EnvironmentChannel.DetachedSession>? = null
    var transportFailure: Throwable? = null
    var rejected = false
    var commitWindowHeld = false
    var acquiredHandshakeLockEnv: EnvironmentId? = null
    var acquiredHandshakeLockToken: String? = null
    var activeReservedPublisher: EnvironmentChannel.ReservedPublisher? = null
    var latestHandshakeRegistration: EnvironmentHandshakeRegistration? = null
    var latestTargetOwner: EnvironmentOwner? = null
    var handedOffFence: EnvironmentChannel.UnconfirmedHandshakeFence? = null
    var parkedPromotion: EnvironmentChannel.PendingLivePromotion? = null

    fun releaseCommitWindowIfHeld() {
        if (commitWindowHeld) {
            commitWindowHeld = false
            sessions.endCommitWindow()
        }
    }

    fun completeActiveReservedSettled() {
        val reservedEntry = activeReservedPublisher ?: return
        activeReservedPublisher = null
        reservedEntry.settled.complete(Unit)
    }

    fun handOffLockToFenceReconciler(
        envId: EnvironmentId,
        token: String,
        registration: EnvironmentHandshakeRegistration,
        targetOwner: EnvironmentOwner,
        abortConfirmed: Boolean = false,
        ownerCheckedPostAbort: Boolean = false,
        pendingPromotion: EnvironmentChannel.PendingLivePromotion? = null,
    ) {
        val fence = registerUnconfirmedFenceToken(
            environmentId = envId,
            lockToken = token,
            targetGeneration = registration.generation,
            previousGeneration = registration.previousGeneration,
            targetOwner = targetOwner,
            expectedEnvOwner = registration.owner,
            needsPgRollback = true,
            abortConfirmed = abortConfirmed,
            ownerCheckedPostAbort = ownerCheckedPostAbort,
            pendingPromotion = pendingPromotion,
        )
        handedOffFence = fence
        acquiredHandshakeLockEnv = null
        acquiredHandshakeLockToken = null
    }

    suspend fun releaseHandshakeLockIfHeld() {
        val envId = acquiredHandshakeLockEnv ?: return
        val token = acquiredHandshakeLockToken ?: return
        acquiredHandshakeLockEnv = null
        acquiredHandshakeLockToken = null
        withContext(NonCancellable) {
            val released = releaseHandshakeLockAuthoritatively(envId, token)
            val confirmedGone = when (released) {
                TriBoolResult.True -> true
                TriBoolResult.False -> checkHandshakeLockHeldAuthoritatively(envId, token) == TriBoolResult.False
                TriBoolResult.Unavailable -> false
            }
            if (!confirmedGone) {
                wsSessionLogger.warn {
                    "Could not confirm release of distributed handshake lock for '$envId'; retaining concrete fence token."
                }
                onEnvironmentUnsettled("environment_handshake_lock_release_unconfirmed")
                val reg = latestHandshakeRegistration
                val isPublished = publishedSession != null
                val fence = registerUnconfirmedFenceToken(
                    environmentId = envId,
                    lockToken = token,
                    targetGeneration = reg?.generation,
                    previousGeneration = reg?.previousGeneration,
                    targetOwner = latestTargetOwner,
                    expectedEnvOwner = reg?.owner,
                    needsPgRollback = !isPublished && reg != null,
                )
                markHandshakeLockInactive(token)
                ensureBackgroundFenceReconciler(fence)
            } else {
                markHandshakeLockInactive(token)
            }
        }
    }

    suspend fun reject(code: HandshakeErrorCode, message: String) {
        if (!isHandshakeOpen) return
        rejected = true
        sendHandshakeRejection(session, code, message)
    }

    suspend fun settlePendingDetachedPrevious() {
        val pending = pendingDetachedPrevious ?: return
        pendingDetachedPrevious = null
        settleDetachedSession(
            live = pending.first,
            detached = pending.second,
            reason = DisconnectReason.GenerationSuperseded,
            revokeAllEnvironmentCredentials = false,
        )
    }

    suspend fun admit(hello: EnvironmentControlFrame.AgentHello): LiveAgentSession? =
        admissionLockFor(hello.environmentId).withLock {
            if (!sessions.canProceedUnpublished(handshake)) return@withLock null
            val rejection = validateAgentHandshake(
                hello = hello,
                token = tokenContext,
                backendInstanceId = backendInstanceId,
                isEnvironmentRevoked = false,
                expectedProtocolVersion = expectedProtocolVersion,
            )
            if (rejection != null) {
                reject(rejection, handshakeRejectionMessage(rejection, hello, backendInstanceId, expectedProtocolVersion))
                return@withLock null
            }

            // 1. Read-only PG preflight BEFORE acquiring the distributed handshake lock or touching
            // PG `next_connection_generation` / Redis owners (`P1-5 A`).
            val preflight = try {
                withContext(store.ioDispatcher) { store.inspectHandshakeEnvironment(hello.environmentId) }
            } catch (_: StorageHandoff) {
                reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                return@withLock null
            }
            if (preflight == null) {
                reject(HandshakeErrorCode.ENVIRONMENT_REVOKED, "Environment '${hello.environmentId}' has been revoked.")
                return@withLock null
            }

            suspend fun rollbackOrMarkUnsettled(
                code: String,
                registration: EnvironmentHandshakeRegistration,
                lockToken: String,
            ): Boolean {
                // Fence BEFORE mutating PG (`P1-5 C/D2`): refresh distributed lock in either
                // `active:<token>` or `aborted:<token>` state so a stale executor whose lock
                // expired or was stolen NEVER alters PG, while a pre-seal aborted attempt retains
                // exclusive authority to restore PG cleanly back to `previousGeneration`.
                if (!renewHandshakeLockForRollbackBounded(hello.environmentId, lockToken, HandshakeDistributedLockTtlMillis)) {
                    onEnvironmentUnsettled("environment_handshake_lock_lost_before_rollback")
                    return false
                }
                val rolledBack = try {
                    withContext(NonCancellable + store.ioDispatcher) {
                        store.rollbackUnpublishedGeneration(
                            environmentId = hello.environmentId,
                            expectedNewGeneration = registration.generation,
                            previousGeneration = registration.previousGeneration,
                        )
                    }
                } catch (rollbackFailure: Exception) {
                    wsSessionLogger.warn(diagnostics.forLog(rollbackFailure)) {
                        "Failed to roll back unpublished generation for '${hello.environmentId}' ($code)."
                    }
                    false
                }
                if (!rolledBack) {
                    // CAS missed or threw (`P1-5 B/C`): inspect row-lock-serialized PG state (`FOR UPDATE`)
                    // and NEVER infer safety from `currentPgGen > registration.generation` alone.
                    val safe = try {
                        val current = withContext(NonCancellable + store.ioDispatcher) {
                            store.inspectHandshakeEnvironmentLocked(hello.environmentId)
                        }
                        when {
                            current == null -> true
                            current.owner != registration.owner -> true
                            current.currentGeneration == registration.previousGeneration -> {
                                if (!isHandshakeLockStillHeld(hello.environmentId, lockToken)) {
                                    false
                                } else {
                                    val prevGen = registration.previousGeneration
                                    val redisOwner = readRedisOwnerAuthoritatively(hello.environmentId)
                                    when (prevGen) {
                                        null -> redisOwner === RedisOwnerReadResult.Absent
                                        else -> redisOwner is RedisOwnerReadResult.Found && redisOwner.owner.generation == prevGen
                                    }
                                }
                            }
                            current.currentGeneration != null &&
                                current.currentGeneration.value > registration.generation.value -> {
                                when (val redisOwner = readRedisOwnerAuthoritatively(hello.environmentId)) {
                                    is RedisOwnerReadResult.Found ->
                                        redisOwner.owner.generation.value >= current.currentGeneration.value
                                    RedisOwnerReadResult.Absent,
                                    RedisOwnerReadResult.Unavailable -> false
                                }
                            }
                            else -> false
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (!safe) {
                        onEnvironmentUnsettled(code)
                    }
                    return safe
                }
                // CAS hit (PG restored to `previousGeneration`, `P1-5 C/D2`):
                // Safe ONLY if we still exclusively own the lock (`active:` or `aborted:`) AND
                // Redis authoritatively confirms the restored generation.
                if (!isHandshakeLockStillHeld(hello.environmentId, lockToken)) {
                    onEnvironmentUnsettled("${code}_lock_lost")
                    return false
                }
                val prevGen = registration.previousGeneration
                val redisOwner = readRedisOwnerAuthoritatively(hello.environmentId)
                val restoredGenConfirmed = when (prevGen) {
                    null -> redisOwner === RedisOwnerReadResult.Absent
                    else -> redisOwner is RedisOwnerReadResult.Found && redisOwner.owner.generation == prevGen
                }
                if (!restoredGenConfirmed) {
                    onEnvironmentUnsettled("${code}_prev_gen_unconfirmed")
                    return false
                }
                return true
            }

            /**
             * Executes [rollbackOrMarkUnsettled] and, whenever PG recovery is NOT authoritatively
             * confirmed (`false`), immediately transfers the concrete [lockToken] to the background
             * fence reconciler (`unconfirmedFenceTokens`) so `finally` NEVER releases the shared
             * distributed lock prematurely (`P1-5 B/D2`).
             */
            suspend fun rollbackOrHandOffFence(
                code: String,
                registration: EnvironmentHandshakeRegistration,
                lockToken: String,
                abortConfirmed: Boolean = false,
                ownerCheckedPostAbort: Boolean = false,
            ): Boolean {
                val pgSettled = rollbackOrMarkUnsettled(code, registration, lockToken)
                if (!pgSettled) {
                    val target = latestTargetOwner ?: EnvironmentOwner(
                        generation = registration.generation,
                        replicaId = replicaId,
                        kodexHome = hello.kodexHome,
                        envOwner = registration.owner,
                    )
                    handOffLockToFenceReconciler(
                        envId = hello.environmentId,
                        token = lockToken,
                        registration = registration,
                        targetOwner = target,
                        abortConfirmed = abortConfirmed,
                        ownerCheckedPostAbort = ownerCheckedPostAbort,
                        pendingPromotion = null,
                    )
                }
                return pgSettled
            }

            suspend fun verifyPgUnchangedOrMarkUnsettled(
                code: String,
                expectedOwner: ResourceOwner,
                expectedPrevious: ConnectionGeneration?,
                lockToken: String,
                pgAttemptDone: CompletableDeferred<Unit>,
            ) {
                // Row-lock serialized verification + safe compensation (`P1-5 C`):
                // 1. Wait bounded for the original JDBC attempt coroutine/thread to exit.
                // 2. Acquire a PG row lock (`SELECT ... FOR UPDATE` with `lock_timeout = 2000ms`) so
                //    any still-finishing server transaction MUST commit/roll back before we read.
                // 3. If PG did NOT advance (`current == expectedPrevious`), declare safe ONLY while
                //    we still exclusively hold the lock.
                // 4. If PG committed this exact attempt's unpublished generation (`expectedPrevious + 1`)
                //    with unchanged owner (before any Welcome or Redis claim ever ran), atomically
                //    transition our lock to `aborted:<token>`, confirm Redis still holds `expectedPrevious`,
                //    and safely roll back PG back to `expectedPrevious` so live `A` keeps full PG+Redis
                //    settlement eligibility instead of leaving an orphaned `n+1`.
                val expectedCommittedGen = ConnectionGeneration((expectedPrevious?.value ?: 0L) + 1L)
                val safe = try {
                    withContext(NonCancellable) {
                        val attemptExited = withTimeoutOrNull(HandshakePgLockWaitTimeoutMillis) {
                            pgAttemptDone.await()
                            true
                        } == true
                        if (!attemptExited) return@withContext false
                        val current = withContext(store.ioDispatcher) {
                            store.inspectHandshakeEnvironmentLocked(hello.environmentId)
                        }
                        when {
                            current == null -> true
                            current.owner != expectedOwner -> true
                            current.currentGeneration == expectedPrevious ->
                                isHandshakeLockStillHeld(hello.environmentId, lockToken)
                            current.currentGeneration == expectedCommittedGen -> {
                                val aborted = abortHandshakeLockBounded(
                                    hello.environmentId,
                                    lockToken,
                                    HandshakeDistributedLockRenewTtlMillis,
                                )
                                if (!aborted) {
                                    onEnvironmentUnsettled("environment_handshake_lock_lost_before_rollback")
                                    return@withContext false
                                }
                                val redisOwner = readRedisOwnerAuthoritatively(hello.environmentId)
                                val redisMatchesExpectedPrev = when (expectedPrevious) {
                                    null -> redisOwner === RedisOwnerReadResult.Absent
                                    else -> redisOwner is RedisOwnerReadResult.Found &&
                                        redisOwner.owner.generation == expectedPrevious
                                }
                                if (!redisMatchesExpectedPrev) {
                                    return@withContext false
                                }
                                wsSessionLogger.warn {
                                    "Row-lock verification confirmed PG committed unpublished generation=" +
                                        "${expectedCommittedGen.value} for '${hello.environmentId}' ($code); " +
                                        "rolling back under aborted handshake lock to previousGeneration=${expectedPrevious?.value}."
                                }
                                rollbackOrHandOffFence(
                                    code = code,
                                    registration = EnvironmentHandshakeRegistration(
                                        generation = expectedCommittedGen,
                                        owner = expectedOwner,
                                        previousGeneration = expectedPrevious,
                                    ),
                                    lockToken = lockToken,
                                    abortConfirmed = true,
                                    ownerCheckedPostAbort = true,
                                )
                                // rollbackOrHandOffFence already recorded unsettled and retained lock on any failure.
                                true
                            }
                            else -> false
                        }
                    }
                } catch (_: Exception) {
                    false
                }
                if (!safe) {
                    onEnvironmentUnsettled(code)
                }
            }

            // Acquire short-TTL distributed per-environment handshake lock BEFORE any PG generation
            // bump so concurrent cross-replica handshakes cannot interleave `n -> n+1 -> n+2` (`P1-5 C`).
            val lockToken = "$replicaId:${UUID.randomUUID()}"
            val lockAcquired = try {
                withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
                    owners.tryAcquireHandshakeLock(hello.environmentId, lockToken, HandshakeDistributedLockTtlMillis)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (lockFailure: Exception) {
                wsSessionLogger.warn(diagnostics.forLog(lockFailure)) {
                    "Failed to acquire distributed handshake lock for '${hello.environmentId}'."
                }
                null
            }
            if (lockAcquired != true) {
                rejected = true
                withContext(NonCancellable) {
                    closeSocket(session, EnvironmentClose(1001, "Environment handshake already in progress."))
                }
                return@withLock null
            }
            acquiredHandshakeLockEnv = hello.environmentId
            acquiredHandshakeLockToken = lockToken
            markHandshakeLockActive(lockToken)

            var expectedOwner = preflight.owner
            var expectedPriorGeneration = preflight.currentGeneration

            for (attempt in 0 until 2) {
                val preAuthorized = try {
                    refreshStdioForHandshake(hello.environmentId, expectedOwner)
                    withContext(store.ioDispatcher) { auth.isTokenActive(tokenContext.tokenId) }
                } catch (_: StorageHandoff) {
                    reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                    return@withLock null
                }
                if (!preAuthorized || !sessions.canProceedUnpublished(handshake)) return@withLock null

                // 2. Enter bounded pre-seal commit window BEFORE mutating PG or Redis (`P1-5 B/C`).
                // While this window is held, pre-seal cannot flip `sealedFlag = true` mid-commit,
                // preventing PG generation bumps from being stranded by a racing pre-seal.
                if (!sessions.tryBeginCommitWindow(handshake)) return@withLock null
                commitWindowHeld = true
                var ownerChangedTo: ResourceOwner? = null
                var beforeCommitPassedMark: ComparableTimeMark? = null
                val pgAttemptDone = CompletableDeferred<Unit>()
                val pgAttemptScope = CoroutineScope(SupervisorJob() + store.ioDispatcher)
                val pgAttemptJob = pgAttemptScope.async {
                    try {
                        store.registerHandshakeAttempt(
                            environmentId = hello.environmentId,
                            displayName = hello.displayName,
                            osPlatform = hello.osPlatform,
                            hostname = hello.hostname,
                            discoveredShells = hello.discoveredShells,
                            hostDefaultShell = hello.hostDefaultShell,
                            expectedOwner = expectedOwner,
                            expectedPreviousGeneration = expectedPriorGeneration,
                            checkExpectedPreviousGeneration = true,
                            beforeCommit = {
                                val ok = sessions.canCommitInWindow(handshake) &&
                                    renewHandshakeLockSync(
                                        hello.environmentId,
                                        lockToken,
                                        HandshakeDistributedLockRenewTtlMillis,
                                    ) &&
                                    sessions.canCommitInWindow(handshake)
                                if (ok) {
                                    beforeCommitPassedMark = timeSource.markNow()
                                }
                                ok
                            },
                        )
                    } finally {
                        pgAttemptDone.complete(Unit)
                    }
                }
                val registerResult = try {
                    pgAttemptJob.await()
                } catch (cancelled: CancellationException) {
                    pgAttemptJob.cancel()
                    verifyPgUnchangedOrMarkUnsettled(
                        code = "environment_handshake_pg_commit_cancelled_unknown",
                        expectedOwner = expectedOwner,
                        expectedPrevious = expectedPriorGeneration,
                        lockToken = lockToken,
                        pgAttemptDone = pgAttemptDone,
                    )
                    throw cancelled
                } catch (_: StorageHandoff) {
                    pgAttemptJob.cancel()
                    reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                    return@withLock null
                } catch (failure: Exception) {
                    pgAttemptJob.cancel()
                    verifyPgUnchangedOrMarkUnsettled(
                        code = "environment_handshake_pg_commit_error_unknown",
                        expectedOwner = expectedOwner,
                        expectedPrevious = expectedPriorGeneration,
                        lockToken = lockToken,
                        pgAttemptDone = pgAttemptDone,
                    )
                    throw failure
                } finally {
                    pgAttemptScope.cancel()
                }

                val registration = when (registerResult) {
                    is EnvironmentHandshakeRegisterResult.Committed -> registerResult.registration
                    EnvironmentHandshakeRegisterResult.Revoked -> {
                        reject(HandshakeErrorCode.ENVIRONMENT_REVOKED, "Environment '${hello.environmentId}' has been revoked.")
                        return@withLock null
                    }
                    EnvironmentHandshakeRegisterResult.AbortedBeforeCommit -> return@withLock null
                    is EnvironmentHandshakeRegisterResult.OwnerChanged -> {
                        ownerChangedTo = registerResult.actualOwner
                        null
                    }
                }
                if (registration == null) {
                    // PG rolled back with zero write; exit commit window and re-authorize against updated owner once.
                    releaseCommitWindowIfHeld()
                    val refreshed = try {
                        withContext(store.ioDispatcher) { store.inspectHandshakeEnvironment(hello.environmentId) }
                    } catch (_: StorageHandoff) {
                        reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                        return@withLock null
                    } ?: run {
                        reject(HandshakeErrorCode.ENVIRONMENT_REVOKED, "Environment '${hello.environmentId}' has been revoked.")
                        return@withLock null
                    }
                    expectedOwner = ownerChangedTo ?: refreshed.owner
                    expectedPriorGeneration = refreshed.currentGeneration
                    continue
                }

                latestHandshakeRegistration = registration
                latestTargetOwner = EnvironmentOwner(registration.generation, replicaId, hello.kodexHome, registration.owner)

                // Post-COMMIT duration & active-lock fence (`P1-5 C`): if JDBC COMMIT stalled past
                // the safe window or active lock renewal fails, NEVER send BackendWelcome or claim
                // Redis; transition lock to `aborted:<token>` and safely roll back PG or mark unsettled.
                val commitElapsedMs = beforeCommitPassedMark?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
                val postCommitLockHealthy = commitElapsedMs < HandshakePgMaxCommitWindowMillis &&
                    renewHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                if (!postCommitLockHealthy) {
                    val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                    rollbackOrHandOffFence(
                        code = "environment_handshake_pg_late_commit_rollback_unconfirmed",
                        registration = registration,
                        lockToken = lockToken,
                        abortConfirmed = aborted,
                    )
                    return@withLock null
                }

                var published = false
                var reserved = false
                var claimStarted = false
                val created = LiveAgentSession(
                    environmentId = hello.environmentId,
                    tokenId = tokenContext.tokenId,
                    generation = registration.generation,
                    kodexHome = hello.kodexHome,
                    wsSession = session,
                    envOwner = registration.owner,
                    lastActivityMark = timeSource.markNow(),
                    sessionJob = loopJob,
                    phase = SessionPhase.Staging,
                )
                try {
                    // 3. Send BackendWelcome BEFORE Redis claim and BEFORE Live publication so a
                    // broken socket never detaches local `previous` or overwrites Redis (`P1-5 B`).
                    val welcome = EnvironmentControlFrame.BackendWelcome(
                        protocolVersion = expectedProtocolVersion,
                        backendInstanceId = backendInstanceId,
                        environmentId = hello.environmentId,
                        connectionGeneration = registration.generation,
                        heartbeatIntervalMillis = config.heartbeatIntervalMillis,
                        deadTimeoutMillis = config.deadTimeoutMillis,
                    )
                    val welcomeSent = try {
                        withTimeoutOrNull(HandshakeWelcomeSendTimeoutMillis) {
                            session.sendControl(welcome)
                            true
                        } == true
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        wsSessionLogger.warn(diagnostics.forLog(error)) {
                            "Could not send BackendWelcome to '${hello.environmentId}' generation=${registration.generation.value}."
                        }
                        false
                    }
                    if (!welcomeSent) {
                        val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                        rollbackOrHandOffFence(
                            code = "environment_handshake_welcome_rollback_unconfirmed",
                            registration = registration,
                            lockToken = lockToken,
                            abortConfirmed = aborted,
                        )
                        return@withLock null
                    }

                    // 4. Verify PG currency and refresh active distributed lock BEFORE reserving or
                    // claiming Redis so any abort here leaves old owner A completely untouched (`P1-5 B/C`).
                    if (!isCurrent(created) ||
                        !renewHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                    ) {
                        val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                        rollbackOrHandOffFence(
                            code = "environment_handshake_pre_claim_aborted_rollback_unconfirmed",
                            registration = registration,
                            lockToken = lockToken,
                            abortConfirmed = aborted,
                        )
                        return@withLock null
                    }

                    // 5. Atomically reserve the local publish slot (`Publishing`) together with
                    // [lockToken] strictly while `phase == Open` BEFORE Redis `claimWithHandshakeLock`
                    // so commit-window timeout can fence & abort [lockToken] before `Sealed` (`P1-5 B/D2`).
                    val reservedEntry = sessions.tryReservePublishInCommitWindow(
                        handshake = handshake,
                        created = created,
                        lockToken = lockToken,
                        previousGeneration = registration.previousGeneration,
                    )
                    if (reservedEntry == null) {
                        val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                        rollbackOrHandOffFence(
                            code = "environment_handshake_reserve_rejected_rollback_unconfirmed",
                            registration = registration,
                            lockToken = lockToken,
                            abortConfirmed = aborted,
                        )
                        return@withLock null
                    }
                    activeReservedPublisher = reservedEntry
                    reserved = true
                    onAfterReserveBeforeClaimForTest?.invoke(hello.environmentId)

                    // 6. Local pre-send fence check (`P1-5 D2`): if pre-seal timeout already fenced
                    // this reservation before sending `claimWithHandshakeLock`, abort immediately
                    // without ever emitting a late Redis claim and safely roll back PG.
                    if (reservedEntry.claimFencedBeforeSend.get()) {
                        sessions.abortReservedPublish(created, completeSettled = false)
                        reserved = false
                        val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                        rollbackOrHandOffFence(
                            code = "environment_handshake_fenced_before_claim_rollback_unconfirmed",
                            registration = registration,
                            lockToken = lockToken,
                            abortConfirmed = aborted,
                        )
                        return@withLock null
                    }

                    // 7. Execute atomic Lua `claimWithHandshakeLock`, authoritative read-back
                    // reconciliation (retaining `newWs` on double-unknown `Unavailable`), and pure
                    // in-memory `commitReservedLive` inside `NonCancellable` (`P1-5 B/C/D2`).
                    claimStarted = true
                    val targetOwner = created.owner(replicaId)
                    fun promoteReservedToLive(authoritativeRedisClaimConfirmed: Boolean): LiveAgentSession {
                        val publishResult = sessions.commitReservedLive(
                            created = created,
                            authoritativeRedisClaimConfirmed = authoritativeRedisClaimConfirmed,
                        )
                        reserved = false
                        published = true
                        publishedSession = created
                        if (publishResult.detachedPrevious != null) {
                            pendingDetachedPrevious = checkNotNull(publishResult.previous) to publishResult.detachedPrevious
                        }
                        if (publishResult.fencedBeforeCommit) {
                            // Claim was already in flight when pre-seal fenced this reservation, and
                            // Redis authoritatively committed B: complete Live handoff to settle A
                            // cleanly while retaining fail-closed/unsettled fault state.
                            onEnvironmentUnsettled("environment_handshake_late_claim_committed_after_fence")
                        }
                        onEnvironmentStateChanged()
                        return created
                    }
                    val claimedSession = withContext(NonCancellable) {
                        if (reservedEntry.claimFencedBeforeSend.get()) {
                            sessions.abortReservedPublish(created, completeSettled = false)
                            reserved = false
                            val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                            rollbackOrHandOffFence(
                                code = "environment_handshake_fenced_before_claim_rollback_unconfirmed",
                                registration = registration,
                                lockToken = lockToken,
                                abortConfirmed = aborted,
                            )
                            return@withContext null
                        }
                        val claimed = try {
                            withTimeoutOrNull(HandshakeOwnerClaimTimeoutMillis) {
                                owners.claimWithHandshakeLock(hello.environmentId, targetOwner, lockToken)
                            }
                        } catch (claimFailure: Exception) {
                            wsSessionLogger.warn(diagnostics.forLog(claimFailure)) {
                                "Failed to claim Redis owner for '${hello.environmentId}' generation=${registration.generation.value}."
                            }
                            null
                        }
                        when (claimed) {
                            true -> promoteReservedToLive(authoritativeRedisClaimConfirmed = true)
                            false -> {
                                // Atomic Lua rejected claim (e.g. `aborted:<token>` after pre-seal
                                // timeout or lock stolen): remove local reservation and restore PG
                                // under `renewHandshakeLockForRollback` (`P1-5 D2`). If PG rollback
                                // fails, hand off concrete lockToken to background reconciler!
                                sessions.abortReservedPublish(created, completeSettled = false)
                                reserved = false
                                rollbackOrHandOffFence(
                                    code = "environment_handshake_claim_lost_rollback_unconfirmed",
                                    registration = registration,
                                    lockToken = lockToken,
                                    abortConfirmed = reservedEntry.lockAbortedConfirmed.get(),
                                )
                                null
                            }
                            null -> {
                                // Claim response lost or timed out (`P1-5 B`): NEVER blindly release `B`
                                // or assume unapplied; reconcile authoritatively via `owners.current`.
                                var reconciledSession: LiveAgentSession? = null
                                suspend fun trySettleDefinitive(read: RedisOwnerReadResult): Boolean {
                                    if (read is RedisOwnerReadResult.Found && read.owner == targetOwner) {
                                        reconciledSession = promoteReservedToLive(authoritativeRedisClaimConfirmed = true)
                                        return true
                                    }
                                    if (read is RedisOwnerReadResult.Unavailable) {
                                        return false
                                    }
                                    // `read` is `Found(other != targetOwner)` or `Absent`.
                                    // Non-owner settlement REQUIRES BOTH (`P1-5 B`):
                                    //   1. Confirmed `abortHandshakeLockBounded == true` (lock atomically in
                                    //      `aborted:<token>` so no delayed in-flight claim can ever commit), AND
                                    //   2. A fresh post-abort authoritative `readRedisOwnerAuthoritatively`
                                    //      confirming non-owner (`Found(other)` or `Absent`), AND
                                    //   3. Confirmed PG rollback (returning `true` from `rollbackOrHandOffFence`);
                                    //      if PG rollback fails, `rollbackOrHandOffFence` transfers `lockToken`
                                    //      (with `abortConfirmed=true, ownerCheckedPostAbort=true`) to the
                                    //      background fence reconciler and we return `false` so `finally` NEVER
                                    //      releases the shared handshake lock prematurely!
                                    val aborted = abortHandshakeLockBounded(
                                        hello.environmentId,
                                        lockToken,
                                        HandshakeDistributedLockRenewTtlMillis,
                                    )
                                    if (!aborted) {
                                        val postFailRead = readRedisOwnerAuthoritatively(hello.environmentId)
                                        if (postFailRead is RedisOwnerReadResult.Found && postFailRead.owner == targetOwner) {
                                            reconciledSession = promoteReservedToLive(authoritativeRedisClaimConfirmed = true)
                                            return true
                                        }
                                        return false
                                    }
                                    return when (val verifyRead = readRedisOwnerAuthoritatively(hello.environmentId)) {
                                        is RedisOwnerReadResult.Found -> {
                                            if (verifyRead.owner == targetOwner) {
                                                reconciledSession = promoteReservedToLive(authoritativeRedisClaimConfirmed = true)
                                                true
                                            } else {
                                                sessions.abortReservedPublish(created, completeSettled = false)
                                                reserved = false
                                                rollbackOrHandOffFence(
                                                    code = "environment_handshake_claim_unknown_reconciled_rollback_unconfirmed",
                                                    registration = registration,
                                                    lockToken = lockToken,
                                                    abortConfirmed = true,
                                                    ownerCheckedPostAbort = true,
                                                )
                                            }
                                        }
                                        RedisOwnerReadResult.Absent -> {
                                            sessions.abortReservedPublish(created, completeSettled = false)
                                            reserved = false
                                            rollbackOrHandOffFence(
                                                code = "environment_handshake_claim_unknown_reconciled_rollback_unconfirmed",
                                                registration = registration,
                                                lockToken = lockToken,
                                                abortConfirmed = true,
                                                ownerCheckedPostAbort = true,
                                            )
                                        }
                                        RedisOwnerReadResult.Unavailable -> false
                                    }
                                }

                                // Register unresolved reconciliation IMMEDIATELY upon lost/timed-out claim
                                // (before even the first `owners.current` read) so live `A` cannot race
                                // into premature self-detach while the first authoritative read is in flight.
                                registerUnresolvedPublishReconciliation(hello.environmentId, targetOwner.generation)
                                try {
                                    var authoritative = readRedisOwnerAuthoritatively(hello.environmentId)
                                    var resolvedByReconcile = trySettleDefinitive(authoritative)
                                    if (!resolvedByReconcile && handedOffFence == null) {
                                        // Double-unknown / unconfirmed-abort reconciliation (`P1-5 B`):
                                        // record unknown responsibility immediately, keep both local
                                        // `unresolvedPublishReconciliations` AND shared Redis `handshake-lock`
                                        // alive (via per-iteration renewal) so live `A` on THIS or ANY OTHER
                                        // replica does not prematurely self-detach while `B` retains `newWs`.
                                        onEnvironmentUnsettled("environment_handshake_redis_claim_unknown")
                                        val reconcileDeadline = timeSource.markNow() + doubleUnknownReconcileMaxMillis.milliseconds
                                        var socketDisconnectedDuringReconcile = false
                                        coroutineScope {
                                            val socketClosed = CompletableDeferred<Unit>()
                                            val closeWatcher = launch {
                                                try {
                                                    session.awaitClose()
                                                } catch (_: Exception) {
                                                    // Treat watcher transport errors as socket closure.
                                                } finally {
                                                    socketClosed.complete(Unit)
                                                }
                                            }
                                            try {
                                                while (!resolvedByReconcile &&
                                                    handedOffFence == null &&
                                                    !socketClosed.isCompleted &&
                                                    isAcceptingConnections
                                                ) {
                                                    val remainingMs = (reconcileDeadline - timeSource.markNow()).inWholeMilliseconds
                                                    if (remainingMs <= 0L) break
                                                    val sleepMs = minOf(doubleUnknownReconcilePollMillis, remainingMs)
                                                    withTimeoutOrNull(sleepMs) { socketClosed.await() }
                                                    if (socketClosed.isCompleted) break
                                                    // Refresh distributed handshake lock (`active:` or `aborted:`) so
                                                    // cross-replica `hasAnyHandshakeLock` remains continuously true.
                                                    renewHandshakeLockForRollbackBounded(
                                                        hello.environmentId,
                                                        lockToken,
                                                        HandshakeDistributedLockRenewTtlMillis,
                                                    )
                                                    authoritative = readRedisOwnerAuthoritatively(hello.environmentId)
                                                    if (authoritative !is RedisOwnerReadResult.Unavailable &&
                                                        trySettleDefinitive(authoritative)
                                                    ) {
                                                        resolvedByReconcile = true
                                                        break
                                                    }
                                                }
                                                if (!resolvedByReconcile && handedOffFence == null && !socketClosed.isCompleted) {
                                                    authoritative = readRedisOwnerAuthoritatively(hello.environmentId)
                                                    if (authoritative !is RedisOwnerReadResult.Unavailable &&
                                                        trySettleDefinitive(authoritative)
                                                    ) {
                                                        resolvedByReconcile = true
                                                    }
                                                }
                                                socketDisconnectedDuringReconcile = socketClosed.isCompleted
                                            } finally {
                                                closeWatcher.cancel()
                                            }
                                        }
                                        if (!resolvedByReconcile && handedOffFence == null) {
                                            // Still unconfirmable when reconcile budget elapsed, socket closed,
                                            // or host stopped (`P1-5 B/D2`): persist the concrete lock token in
                                            // `unconfirmedFenceTokens` and transfer lock ownership to the
                                            // channel-scoped single-flight background reconciler WITHOUT
                                            // releasing the shared Redis lock (preserving cross-replica A).
                                            // Scheme A: if `newWs` is STILL OPEN and host is accepting connections,
                                            // detach from `reservedPublishers` while preserving `created` in
                                            // `SessionPhase.Publishing` via `PendingLivePromotion` so background
                                            // read-back of `Found(targetOwner)` promotes `B` to real `Live`!
                                            // Scheme B: if `newWs` physically disconnected or host is closing,
                                            // pass `pendingPromotion = null` (background will NEVER delete B!).
                                            val promotion = if (!socketDisconnectedDuringReconcile && isAcceptingConnections) {
                                                val fenced = sessions.detachReservedPublishForFencePromotion(created)
                                                reserved = false
                                                EnvironmentChannel.PendingLivePromotion(
                                                    session = created,
                                                    fencedBeforeCommit = fenced,
                                                ).also { parkedPromotion = it }
                                            } else {
                                                sessions.abortReservedPublish(created, completeSettled = false)
                                                reserved = false
                                                null
                                            }
                                            handOffLockToFenceReconciler(
                                                envId = hello.environmentId,
                                                token = lockToken,
                                                registration = registration,
                                                targetOwner = targetOwner,
                                                pendingPromotion = promotion,
                                            )
                                        }
                                    }
                                } finally {
                                    clearUnresolvedPublishReconciliation(hello.environmentId, targetOwner.generation)
                                }
                                reconciledSession
                            }
                        }
                    }
                    return@withLock claimedSession
                } catch (cancelled: CancellationException) {
                    if (!published) {
                        if (reserved) {
                            sessions.abortReservedPublish(created, completeSettled = false)
                            reserved = false
                        }
                        if (claimStarted) {
                            if (handedOffFence == null) {
                                handOffLockToFenceReconciler(
                                    envId = hello.environmentId,
                                    token = lockToken,
                                    registration = registration,
                                    targetOwner = created.owner(replicaId),
                                )
                            }
                            onEnvironmentUnsettled("environment_handshake_claim_cancelled_unsettled")
                        } else {
                            val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                            rollbackOrHandOffFence(
                                code = "environment_handshake_cancelled_after_pg_rollback_unconfirmed",
                                registration = registration,
                                lockToken = lockToken,
                                abortConfirmed = aborted,
                            )
                        }
                    }
                    throw cancelled
                } catch (failure: Exception) {
                    if (!published) {
                        if (reserved) {
                            sessions.abortReservedPublish(created, completeSettled = false)
                            reserved = false
                        }
                        if (claimStarted) {
                            if (handedOffFence == null) {
                                handOffLockToFenceReconciler(
                                    envId = hello.environmentId,
                                    token = lockToken,
                                    registration = registration,
                                    targetOwner = created.owner(replicaId),
                                )
                            }
                            onEnvironmentUnsettled("environment_handshake_claim_failed_unsettled")
                        } else {
                            val aborted = abortHandshakeLockBounded(hello.environmentId, lockToken, HandshakeDistributedLockRenewTtlMillis)
                            rollbackOrHandOffFence(
                                code = "environment_handshake_failed_after_pg_rollback_unconfirmed",
                                registration = registration,
                                lockToken = lockToken,
                                abortConfirmed = aborted,
                            )
                        }
                    }
                    throw failure
                }
            }
            null
        }

    try {
        val admittedFromHandshake = try {
            withContext(handshake.handshakeJob) {
                val hello = readAgentHello(session, expectedProtocolVersion, ::reject) ?: return@withContext null
                admit(hello)
            }
        } finally {
            // Exact gap-free handoff exit order (`P1-5 B/C/D2`):
            // commitReservedLive/rollbackOrHandOffFence -> settlePendingDetachedPrevious ->
            // (handOffFenceReconciler OR releaseHandshakeLockIfHeld [recording unconfirmedFenceTokens on failure]) ->
            // exitCommitWindow -> completeActiveReservedSettled ->
            // finishHandshakeAdmission -> onHandshakeFinished (HTTP lease).
            // Completing lock release / unconfirmedFenceTokens registration strictly BEFORE
            // `exitCommitWindow()` eliminates any window where `activeCommitWindows == 0` while
            // a failed lock release has not yet been recorded in `unconfirmedFenceTokens`.
            withContext(NonCancellable) {
                try {
                    settlePendingDetachedPrevious()
                } finally {
                    try {
                        val pendingFence = handedOffFence
                        if (pendingFence != null) {
                            handedOffFence = null
                            markHandshakeLockInactive(pendingFence.lockToken)
                            ensureBackgroundFenceReconciler(pendingFence)
                        } else {
                            releaseHandshakeLockIfHeld()
                        }
                    } finally {
                        try {
                            releaseCommitWindowIfHeld()
                        } finally {
                            completeActiveReservedSettled()
                        }
                    }
                }
            }
        }
        val admittedSession = admittedFromHandshake ?: run {
            val promotion = parkedPromotion ?: return
            parkedPromotion = null
            val promoted = awaitPendingFencePromotion(session, promotion) ?: return
            publishedSession = promoted
            promoted
        }
        sessions.finishHandshakeAdmission(handshake)
        onHandshakeFinished()
        val startedAt = admittedSession.lastActivityMark
        withContext(loopJob) {
            inventory.refreshEnvironments()
            runEnvironmentSessionTasks(
                {
                    while (true) {
                        val outgoingItem = admittedSession.outgoing.nextItemOrNull() ?: break
                        when (outgoingItem) {
                            is OutboundWsItem.Control -> try {
                                session.sendControl(outgoingItem.frame)
                            } finally {
                                outgoingItem.settled?.complete(Unit)
                            }
                        }
                    }
                },
                { sessionHeartbeatWatchdog(this@runAgentWebSocketSession, admittedSession, startedAt) },
                { maintainOwnership(admittedSession) },
                { runEnvironmentCommands(admittedSession) },
                { processIncomingAgentFrames(this@runAgentWebSocketSession, session, admittedSession) },
            )
        }
    } catch (cancel: CancellationException) {
        val current = publishedSession
        if (current?.closed == false) transportFailure = cancel.cause ?: cancel
        val drainingHandshake = !handshake.done.isCompleted && !isHandshakeOpen
        if (!currentCoroutineContext().isActive || (!drainingHandshake && current?.closed != true)) throw cancel
    } catch (failure: Exception) {
        if (publishedSession == null) throw failure
        transportFailure = failure
    } finally {
        try {
            withContext(NonCancellable) {
                settlePendingDetachedPrevious()
                val current = publishedSession
                if (current == null) {
                    if (!rejected && !isHandshakeOpen) closeSocket(session, EnvironmentClose(1001, handshakeClosedMessage()))
                    return@withContext
                }
                if (!current.closed) {
                    val failure = transportFailure
                    if (failure is StorageHandoff) {
                        // Post-Welcome storage version fence: stop dispatch, clean generation resources, close 1001.
                        detachSession(current, DisconnectReason.GenerationSuperseded, "Upgrade required.", requireCurrent = true)
                    } else {
                        val details = listOfNotNull(
                            when {
                                !isAcceptingConnections -> DrainingMessage
                                current.phase == SessionPhase.Live -> readWebSocketCloseDiagnostic(session)
                                else -> null
                            },
                            failure?.let { "Transport failure: ${diagnostics.describe(it)}" },
                        ).joinToString(" ").ifBlank { "WebSocket ended without a close reason." }
                        val disconnect = EnvironmentDisconnect(DisconnectReason.SocketClosed, details)
                        if (failure == null) {
                            wsSessionLogger.debug { disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic() }
                        } else {
                            wsSessionLogger.warn(diagnostics.forLog(failure)) {
                                disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic()
                            }
                        }
                        detachSession(current, disconnect.reason, disconnect.details)
                    }
                }
                // An external detach cancels the loop before releasing the lease. Do not let
                // the route return and send its default 1000 ahead of the detacher's 1001.
                if (!current.socketCloseDone.isCompleted) {
                    withTimeoutOrNull(recheck + 3 * SessionCleanupTimeoutMillis + CloseHandshakeTimeoutMillis) {
                        current.socketCloseDone.await()
                    }
                }
                if (!isAcceptingConnections || transportFailure is StorageHandoff) return@withContext
                try {
                    inventory.refreshEnvironments()
                } catch (_: StorageHandoff) {
                    // Storage handoff during post-disconnect refresh requires no warning or retry.
                } catch (failure: Exception) {
                    wsSessionLogger.warn(diagnostics.forLog(failure)) { "Could not refresh environment inventory after disconnect." }
                }
            }
        } finally {
            sessions.finishHandshakeAdmission(handshake)
            loopJob.cancel()
        }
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

private suspend fun EnvironmentChannel.isCurrent(live: LiveAgentSession): Boolean =
    withContext(store.ioDispatcher) { store.isCurrentGeneration(live.environmentId, live.generation) }

internal fun classifyOwnershipLoss(
    revoked: Boolean,
    isCurrent: Boolean,
    leaseRenewed: Boolean,
): DisconnectReason? = when {
    revoked -> DisconnectReason.EnvironmentRevoked
    !isCurrent || !leaseRenewed -> DisconnectReason.GenerationSuperseded
    else -> null
}

/** PG, never the notification payload, fences a superseded or revoked connection even when the hint was lost. */
private suspend fun EnvironmentChannel.maintainOwnership(live: LiveAgentSession) {
    val id = live.environmentId
    val owner = live.owner(replicaId)
    owners.withSubscription(owners.takeover(id), capacity = 1) { signals ->
        while (!live.closed) {
            val revoked = withContext(store.ioDispatcher) { store.isEnvironmentRevoked(id) }
            val reason = if (revoked) {
                DisconnectReason.EnvironmentRevoked
            } else {
                var current = isCurrent(live)
                var reconcilingGen = activePublishReconciliationGeneration(id)
                // Re-verify under bounded admissionLockFor(id) if PG generation appears superseded
                // while no double-unknown reconciliation is active, without blocking indefinitely on
                // a reconciling replacement handshake (`P1-5 B`).
                if (!current && !live.closed && reconcilingGen == null) {
                    val lockedCurrent = withTimeoutOrNull(doubleUnknownReconcilePollMillis) {
                        admissionLockFor(id).withLock { isCurrent(live) }
                    }
                    if (lockedCurrent != null) {
                        current = lockedCurrent
                    }
                    reconcilingGen = activePublishReconciliationGeneration(id)
                }
                // Double-unknown reconciliation protection (`P1-5 B`): while local replacement `B` is
                // actively reconciling `Unavailable` with `PG == reconcilingGen` (environment not
                // revoked and owner unchanged), do NOT prematurely self-detach `A` on `n != n+1` or
                // transient Redis outage; wait for `B` to either promote cleanly or roll back PG to `n`.
                if (!current && !live.closed && reconcilingGen != null) {
                    val preflight = withContext(store.ioDispatcher) { store.inspectHandshakeEnvironment(id) }
                    when {
                        preflight == null -> {
                            detachSession(
                                live,
                                DisconnectReason.EnvironmentRevoked,
                                requireCurrent = true,
                                revokeAllEnvironmentCredentials = true,
                            )
                            return@withSubscription
                        }
                        preflight.owner != live.envOwner -> {
                            detachSession(live, DisconnectReason.GenerationSuperseded)
                            return@withSubscription
                        }
                        preflight.currentGeneration == reconcilingGen -> {
                            runCatching { owners.renew(id, owner) }
                            withTimeoutOrNull(minOf(doubleUnknownReconcilePollMillis, config.heartbeatIntervalMillis)) {
                                signals.receive()
                            }
                            continue
                        }
                        preflight.currentGeneration == live.generation -> {
                            current = true
                        }
                    }
                }
                var leaseRenewed = owners.renew(id, owner)
                // Cross-replica protection (`P1-5 B`): if we still hold the authoritative Redis owner
                // lease (`leaseRenewed == true`), check whether PG shows revocation/scope-transfer
                // (detach immediately) vs a local reconciliation OR a cross-replica handshake lock
                // still active in Redis (`owners.hasAnyHandshakeLock(id) == true`), in which case NEVER
                // detach `A` prematurely on the fixed 4500ms grace while the remote handshake settles.
                if (!current && leaseRenewed && !live.closed) {
                    val preflight = withContext(store.ioDispatcher) { store.inspectHandshakeEnvironment(id) }
                    when {
                        preflight == null -> {
                            detachSession(
                                live,
                                DisconnectReason.EnvironmentRevoked,
                                requireCurrent = true,
                                revokeAllEnvironmentCredentials = true,
                            )
                            return@withSubscription
                        }
                        preflight.owner != live.envOwner -> {
                            current = false
                        }
                        preflight.currentGeneration == live.generation -> {
                            current = true
                        }
                        preflight.currentGeneration == activePublishReconciliationGeneration(id) ||
                            hasAnyHandshakeLockBounded(id) -> {
                            withTimeoutOrNull(minOf(doubleUnknownReconcilePollMillis, config.heartbeatIntervalMillis)) {
                                signals.receive()
                            }
                            continue
                        }
                        else -> {
                            withTimeoutOrNull(HandshakeRemoteCommitGraceMillis) { signals.receive() }
                            if (live.closed) return@withSubscription
                            if (withContext(store.ioDispatcher) { store.isEnvironmentRevoked(id) }) {
                                detachSession(
                                    live,
                                    DisconnectReason.EnvironmentRevoked,
                                    requireCurrent = true,
                                    revokeAllEnvironmentCredentials = true,
                                )
                                return@withSubscription
                            }
                            val rePreflight = withContext(store.ioDispatcher) { store.inspectHandshakeEnvironment(id) }
                            val activeReconcile = activePublishReconciliationGeneration(id)
                            val postGraceRenewed = owners.renew(id, owner)
                            if (rePreflight != null &&
                                rePreflight.owner == live.envOwner &&
                                postGraceRenewed &&
                                ((activeReconcile != null && rePreflight.currentGeneration == activeReconcile) ||
                                    hasAnyHandshakeLockBounded(id))
                            ) {
                                continue
                            }
                            current = admissionLockFor(id).withLock { isCurrent(live) }
                            leaseRenewed = postGraceRenewed
                        }
                    }
                }
                classifyOwnershipLoss(revoked = false, isCurrent = current, leaseRenewed = leaseRenewed)
            }
            if (reason != null) {
                if (reason == DisconnectReason.EnvironmentRevoked) {
                    detachSession(
                        live,
                        DisconnectReason.EnvironmentRevoked,
                        requireCurrent = true,
                        revokeAllEnvironmentCredentials = true,
                    )
                } else {
                    detachSession(live, reason)
                }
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
    startedAt: ComparableTimeMark,
) = sessionHeartbeatWatchdog(newSession, hub.config, hub.timeSource, hub.clock, startedAt) { elapsedSinceActivity ->
    wsSessionLogger.warn {
        "Heartbeat timeout for environment '${newSession.environmentId}' " +
            "generation=${newSession.generation} (idle=${elapsedSinceActivity}ms)"
    }
    hub.detachSession(
        newSession, DisconnectReason.HeartbeatTimeout,
        "No activity for ${elapsedSinceActivity}ms (timeout=${hub.config.deadTimeoutMillis}ms).",
    )
}

internal suspend fun CoroutineScope.sessionHeartbeatWatchdog(
    newSession: LiveAgentSession, config: EnvironmentHubConfig, timeSource: TimeSource.WithComparableMarks,
    clock: Clock, startedAt: ComparableTimeMark = newSession.lastActivityMark, onTimeout: suspend (Long) -> Unit,
) {
    val heartbeatInterval = config.heartbeatIntervalMillis.milliseconds
    val deadTimeout = config.deadTimeoutMillis.milliseconds
    var nextHeartbeatAt = startedAt + heartbeatInterval
    while (isActive && !newSession.closed) {
        val lastActivity = newSession.lastActivityMark
        val now = timeSource.markNow()
        val deadAt = lastActivity + deadTimeout
        if (now >= deadAt) {
            onTimeout((now - lastActivity).inWholeMilliseconds)
            break
        }
        if (now >= nextHeartbeatAt) {
            nextHeartbeatAt = now + heartbeatInterval
            newSession.outgoing.requestHeartbeat(clock.now().toEpochMilliseconds())
        }
        delay(minOf(deadAt, nextHeartbeatAt) - now)
    }
}

internal class HeartbeatWindow(private var persistedAt: ComparableTimeMark) {
    fun sample(receivedAt: ComparableTimeMark, wall: Instant): Instant? {
        if (receivedAt - persistedAt < DbHeartbeatPersistMinIntervalMillis.milliseconds) return null
        persistedAt = receivedAt
        return wall
    }
}

internal suspend fun CoroutineScope.processIncomingAgentFrames(
    hub: EnvironmentChannel,
    session: EnvironmentFrameSession,
    receivingSession: LiveAgentSession,
) {
    val window = HeartbeatWindow(receivingSession.lastActivityMark)

    while (receivingSession.phase == SessionPhase.Live) {
        val frame = session.receive() ?: break
        val receivedAt = hub.timeSource.markNow()
        receivingSession.lastActivityMark = receivedAt
        when (frame) {
            EnvironmentFrame.Ping, EnvironmentFrame.Pong -> continue
            is EnvironmentFrame.Binary -> {
                wsSessionLogger.warn {
                    "Ignoring unsupported binary frame from '${receivingSession.environmentId}' " +
                        "generation=${receivingSession.generation.value}"
                }
                continue
            }
            is EnvironmentFrame.Text -> Unit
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
                        receivingSession.phase == SessionPhase.Live &&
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
                    val heartbeatInstant = hub.clock.now()
                    hub.inventory.updateLiveHeartbeatInMemory(
                        receivingSession.environmentId, receivingSession.generation, heartbeatInstant.toEpochMilliseconds(),
                    )
                    window.sample(receivedAt, heartbeatInstant)?.let { sample ->
                        launch(hub.store.ioDispatcher) {
                            try {
                                if (!hub.store.updateEnvironmentHeartbeat(
                                        receivingSession.environmentId, sample, receivingSession.generation,
                                    )
                                ) {
                                    // Re-verify under bounded admissionLockFor(id), double-unknown
                                    // reconciliation guard, and Redis ownership so neither a local nor
                                    // cross-replica unpublished replacement can prematurely detach A (P1-5 B).
                                    var reconcilingGen = hub.activePublishReconciliationGeneration(receivingSession.environmentId)
                                    val preflight = if (reconcilingGen == null) {
                                        withTimeoutOrNull(hub.doubleUnknownReconcilePollMillis) {
                                            hub.admissionLockFor(receivingSession.environmentId).withLock {
                                                hub.store.inspectHandshakeEnvironment(receivingSession.environmentId)
                                            }
                                        } ?: hub.store.inspectHandshakeEnvironment(receivingSession.environmentId)
                                    } else {
                                        hub.store.inspectHandshakeEnvironment(receivingSession.environmentId)
                                    }
                                    reconcilingGen = hub.activePublishReconciliationGeneration(receivingSession.environmentId)
                                    when {
                                        preflight == null -> hub.detachSession(
                                            receivingSession,
                                            DisconnectReason.EnvironmentRevoked,
                                            requireCurrent = true,
                                            revokeAllEnvironmentCredentials = true,
                                        )
                                        preflight.owner != receivingSession.envOwner -> hub.detachSession(
                                            receivingSession,
                                            DisconnectReason.GenerationSuperseded,
                                        )
                                        preflight.currentGeneration == receivingSession.generation -> Unit
                                        reconcilingGen != null && preflight.currentGeneration == reconcilingGen -> Unit
                                        hub.owners.current(receivingSession.environmentId) !=
                                            receivingSession.owner(hub.replicaId) -> hub.detachSession(
                                            receivingSession,
                                            DisconnectReason.GenerationSuperseded,
                                        )
                                        hub.hasAnyHandshakeLockBounded(receivingSession.environmentId) -> Unit
                                        else -> {
                                            delay(HandshakeRemoteCommitGraceMillis)
                                            if (receivingSession.closed) return@launch
                                            val postGraceReconcile = hub.activePublishReconciliationGeneration(
                                                receivingSession.environmentId,
                                            )
                                            val rechecked = if (postGraceReconcile == null) {
                                                hub.admissionLockFor(receivingSession.environmentId).withLock {
                                                    hub.store.inspectHandshakeEnvironment(receivingSession.environmentId)
                                                }
                                            } else {
                                                hub.store.inspectHandshakeEnvironment(receivingSession.environmentId)
                                            }
                                            val stillRedisOwner = hub.owners.current(receivingSession.environmentId) ==
                                                receivingSession.owner(hub.replicaId)
                                            when {
                                                rechecked == null -> hub.detachSession(
                                                    receivingSession,
                                                    DisconnectReason.EnvironmentRevoked,
                                                    requireCurrent = true,
                                                    revokeAllEnvironmentCredentials = true,
                                                )
                                                rechecked.owner != receivingSession.envOwner -> hub.detachSession(
                                                    receivingSession,
                                                    DisconnectReason.GenerationSuperseded,
                                                )
                                                postGraceReconcile != null && rechecked.currentGeneration == postGraceReconcile -> Unit
                                                stillRedisOwner && hub.hasAnyHandshakeLockBounded(receivingSession.environmentId) -> Unit
                                                rechecked.currentGeneration != receivingSession.generation ||
                                                    !stillRedisOwner -> hub.detachSession(
                                                    receivingSession,
                                                    DisconnectReason.GenerationSuperseded,
                                                )
                                            }
                                        }
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: StorageHandoff) {
                                hub.detachSession(
                                    receivingSession,
                                    DisconnectReason.GenerationSuperseded,
                                    "Upgrade required.",
                                    requireCurrent = true,
                                )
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
                        receivingSession.phase == SessionPhase.Live &&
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
                is EnvironmentControlFrame.AcpLocalProbeResult -> hub.acceptAcpProbeResult(receivingSession, controlFrame)
                is EnvironmentControlFrame.AcpLocalAcquireResult -> hub.acceptAcpAcquireResult(receivingSession, controlFrame)
                is EnvironmentControlFrame.AcpLocalPromptStageResult -> hub.acceptAcpStageResult(receivingSession, controlFrame)
                is EnvironmentControlFrame.AcpLocalPromptCancelAck -> hub.acceptAcpCancelAck(receivingSession, controlFrame)
                is EnvironmentControlFrame.AcpLocalConfigWriteResult -> hub.acceptAcpConfigResult(receivingSession, controlFrame)
                is EnvironmentControlFrame.AcpLocalEventChunk -> hub.acceptAcpEventChunk(receivingSession, controlFrame)

                is EnvironmentControlFrame.AgentHello,
                is EnvironmentControlFrame.BackendWelcome,
                is EnvironmentControlFrame.HandshakeRejected,
                is EnvironmentControlFrame.DispatchCall,
                is EnvironmentControlFrame.CancelCall,
                is EnvironmentControlFrame.McpStdioConfigSync,
                is EnvironmentControlFrame.AcpBridgeClose,
                is EnvironmentControlFrame.AcpLocalProbe,
                is EnvironmentControlFrame.AcpLocalAcquire,
                is EnvironmentControlFrame.AcpLocalRelease,
                is EnvironmentControlFrame.AcpLocalPromptStageChunk,
                is EnvironmentControlFrame.AcpLocalPromptStageAbort,
                is EnvironmentControlFrame.AcpLocalPromptAuthorize,
                is EnvironmentControlFrame.AcpLocalPromptCancel,
                is EnvironmentControlFrame.AcpLocalConfigWrite,
                is EnvironmentControlFrame.AcpLocalEventAck,
                -> wsSessionLogger.warn {
                    "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                        "from '${receivingSession.environmentId}' generation=${receivingSession.generation}"
                }
            }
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
    hub: EnvironmentChannel.SessionRegistry,
    receivingSession: LiveAgentSession,
    controlFrame: EnvironmentControlFrame.CallResult,
): CallResultResolution = synchronized(hub.stateLock) {
    val liveSession = hub.liveSessions[receivingSession.environmentId]
    val activeGeneration = liveSession?.takeIf { it.phase == SessionPhase.Live }?.generation
    if (receivingSession.phase != SessionPhase.Live || liveSession !== receivingSession) {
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
    val resolution = resolveCallResult(hub.sessions, receivingSession, controlFrame)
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
            hub.onEnvironmentStateChanged()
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

internal suspend fun EnvironmentChannel.closeSocket(
    session: EnvironmentFrameSession,
    closeReason: EnvironmentClose,
): Boolean = try {
    withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
        session.close(closeReason)
        true
    } ?: run {
        wsSessionLogger.warn {
            "Timed out sending environment WebSocket close (${closeReason.message})."
        }
        false
    }
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    false
} catch (failure: Exception) {
    wsSessionLogger.debug(diagnostics.forLog(failure)) {
        "Could not send environment WebSocket close (${closeReason.message})."
    }
    false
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
    HandshakeErrorCode.UNAUTHORIZED, HandshakeErrorCode.ROLE_FORBIDDEN ->
        error("Unexpected post-upgrade handshake rejection code: $code")
    HandshakeErrorCode.ENVIRONMENT_REVOKED ->
        "Environment '${hello.environmentId}' has been revoked."
    HandshakeErrorCode.ENVIRONMENT_MISMATCH ->
        "Token is not bound to requested environment '${hello.environmentId}'."
    HandshakeErrorCode.INVALID_HELLO ->
        "Invalid agent_hello payload (displayName, hostname, and kodexHome must be valid)."
}
