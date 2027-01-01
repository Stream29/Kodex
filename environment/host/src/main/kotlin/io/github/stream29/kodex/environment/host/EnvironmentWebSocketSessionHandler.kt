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

internal enum class SessionPhase { Staging, Live, Closed }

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

private suspend fun EnvironmentChannel.readAgentHello(
    session: EnvironmentFrameSession,
    expectedProtocolVersion: String,
    reject: suspend (HandshakeErrorCode, String) -> Unit,
): EnvironmentControlFrame.AgentHello? {
    val firstRead = withTimeoutOrNull(HandshakeTimeoutMillis) {
        runCatching { session.receive() }.also { currentCoroutineContext().ensureActive() }
    }
    if (!isAcceptingConnections) return null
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

public suspend fun EnvironmentChannel.runAgentWebSocketSession(
    session: EnvironmentFrameSession,
    tokenContext: AuthenticatedTokenContext,
    expectedProtocolVersion: String,
    refreshStdioForHandshake: suspend (EnvironmentId, ResourceOwner) -> Unit,
) {
    val parent = currentCoroutineContext()[Job]
    val handshake = sessions.beginHandshakeAdmission(parent) ?: return withContext(NonCancellable) {
        closeSocket(session, EnvironmentClose(1001, DrainingMessage))
    }
    val loopJob = Job(parent)
    var publishedSession: LiveAgentSession? = null
    var transportFailure: Throwable? = null
    var rejected = false

    suspend fun reject(code: HandshakeErrorCode, message: String) {
        if (!isAcceptingConnections) return
        rejected = true
        sendHandshakeRejection(session, code, message)
    }

    suspend fun admit(hello: EnvironmentControlFrame.AgentHello): LiveAgentSession? =
        admissionLockFor(hello.environmentId).withLock {
            if (!isAcceptingConnections) return@withLock null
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

            if (!isAcceptingConnections) return@withLock null
            val registration = try {
                withContext(store.ioDispatcher) {
                    store.registerHandshake(
                        environmentId = hello.environmentId,
                        displayName = hello.displayName,
                        osPlatform = hello.osPlatform,
                        hostname = hello.hostname,
                        discoveredShells = hello.discoveredShells,
                        hostDefaultShell = hello.hostDefaultShell,
                    )
                }
            } catch (_: StorageHandoff) {
                reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                return@withLock null
            }
            if (!isAcceptingConnections) return@withLock null
            if (registration == null) {
                reject(HandshakeErrorCode.ENVIRONMENT_REVOKED, "Environment '${hello.environmentId}' has been revoked.")
                return@withLock null
            }

            val previous = liveSession(hello.environmentId)
            if (previous != null) detachSession(previous, DisconnectReason.GenerationSuperseded)
            val authorized = try {
                refreshStdioForHandshake(hello.environmentId, registration.owner)
                withContext(store.ioDispatcher) {
                    store.isCurrentGeneration(hello.environmentId, registration.generation) && auth.isTokenActive(tokenContext.tokenId)
                }
            } catch (_: StorageHandoff) {
                reject(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, "Upgrade required.")
                return@withLock null
            }
            if (!authorized || !isAcceptingConnections) return@withLock null
            val welcome = EnvironmentControlFrame.BackendWelcome(
                protocolVersion = expectedProtocolVersion,
                backendInstanceId = backendInstanceId,
                environmentId = hello.environmentId,
                connectionGeneration = registration.generation,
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
                    "Could not send BackendWelcome to '${hello.environmentId}' generation=${registration.generation.value}."
                }
                return@withLock null
            }

            val connectedAt = timeSource.markNow()
            val created = LiveAgentSession(
                environmentId = hello.environmentId,
                tokenId = tokenContext.tokenId,
                generation = registration.generation,
                kodexHome = hello.kodexHome,
                wsSession = session,
                envOwner = registration.owner,
                lastActivityMark = connectedAt,
                sessionJob = loopJob,
                phase = SessionPhase.Staging,
            )
            if (!sessions.stageSession(created)) return@withLock null
            publishedSession = created
            if (!isAcceptingConnections || created.closed) return@withLock null
            val claimed = created.claimOwner(
                claim = { owners.claim(hello.environmentId, created.owner(replicaId)) },
                release = { releaseOwner(it) },
            )
            if (!claimed || !isCurrent(created)) {
                if (isAcceptingConnections) detachSession(created, DisconnectReason.GenerationSuperseded)
                return@withLock null
            }
            created.takeIf { sessions.tryPublishAdmittedSession(handshake, it) }
        }

    try {
        val admittedSession = withContext(handshake.handshakeJob) {
            val hello = readAgentHello(session, expectedProtocolVersion, ::reject) ?: return@withContext null
            admit(hello)
        } ?: return
        sessions.finishHandshakeAdmission(handshake)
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
        val drainingHandshake = !handshake.done.isCompleted && !isAcceptingConnections
        if (!currentCoroutineContext().isActive || (!drainingHandshake && current?.closed != true)) throw cancel
    } catch (failure: Exception) {
        if (publishedSession == null) throw failure
        transportFailure = failure
    } finally {
        try {
            withContext(NonCancellable) {
                val current = publishedSession
                if (current == null) {
                    if (!rejected && !isAcceptingConnections) closeSocket(session, EnvironmentClose(1001, DrainingMessage))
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
                classifyOwnershipLoss(revoked = false, isCurrent = isCurrent(live), leaseRenewed = owners.renew(id, owner))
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
                                    hub.detachSession(receivingSession, DisconnectReason.GenerationSuperseded)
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
) {
    try {
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            session.close(closeReason)
        }
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
    } catch (failure: Exception) {
        wsSessionLogger.debug(diagnostics.forLog(failure)) {
            "Could not send environment WebSocket close (${closeReason.message})."
        }
    }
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
