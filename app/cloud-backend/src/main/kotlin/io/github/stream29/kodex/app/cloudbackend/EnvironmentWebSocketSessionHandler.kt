@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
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
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.validateAgentHandshake
import io.ktor.serialization.WebsocketContentConverter
import io.ktor.serialization.deserialize
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.converter
import io.ktor.server.websocket.sendSerialized
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Instant

private val wsSessionLogger = KotlinLogging.logger {}

private const val HandshakeTimeoutMillis: Long = 10_000L
private const val MaxAgentHelloPrecheckChars: Int = 256 * 1024
internal const val DefaultControlOutgoingMaxBytes: Long = 16L * 1024L * 1024L
internal const val DefaultAcpDataOutgoingMaxFrames: Int = 64
internal const val DefaultAcpDataOutgoingMaxBytes: Long = 4L * 1024L * 1024L
private const val MaxConsecutiveControlBeforeAcpTurn: Int = 8
internal const val CloseHandshakeTimeoutMillis: Long = 500L

private val DefaultEnvironmentWsConverter: KotlinxWebsocketSerializationConverter =
    KotlinxWebsocketSerializationConverter(EnvironmentControlJson)

internal enum class ControlEnqueueResult {
    Enqueued,
    NeedSpace,
    Closed,
}

/**
 * Single-writer outbound mailbox for one [LiveAgentSession]:
 * - Independent coalescing heartbeat slot (never blocks, never consumes queue slots).
 * - Bounded byte-budget `controlOutgoing` queue (FIFO ordering for config sync, dispatches, cancels, urgent closes).
 * - Bounded backpressure `acpDataOutgoing` queue (ACP stream chunks + normal close tail barrier).
 */
internal class AgentSessionOutgoing(
    private val generation: ConnectionGeneration,
    controlMaxBytes: Long = DefaultControlOutgoingMaxBytes,
    acpDataMaxFrames: Int = DefaultAcpDataOutgoingMaxFrames,
    acpDataMaxBytes: Long = DefaultAcpDataOutgoingMaxBytes,
) {
    private data class QueuedFrame(val frame: EnvironmentControlFrame, val bytes: Long)

    private class BoundedLane(val maxFrames: Int, val maxBytes: Long) {
        val queue = ArrayDeque<QueuedFrame>()
        val waiters = ArrayDeque<CompletableDeferred<Unit>>()
        var bytes: Long = 0L

        fun hasCapacity(frameBytes: Long): Boolean =
            queue.isEmpty() || (queue.size < maxFrames && bytes + frameBytes <= maxBytes)

        fun push(frame: EnvironmentControlFrame, frameBytes: Long) {
            queue.addLast(QueuedFrame(frame, frameBytes))
            bytes += frameBytes
        }

        fun pop(): EnvironmentControlFrame {
            val item = queue.removeFirst()
            bytes -= item.bytes
            return item.frame
        }

        fun removeMatching(predicate: (EnvironmentControlFrame) -> Boolean): Long {
            var reclaimed = 0L
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (predicate(item.frame)) {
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
    private val control = BoundedLane(Int.MAX_VALUE, controlMaxBytes)
    private val acpData = BoundedLane(acpDataMaxFrames, acpDataMaxBytes)
    private var consecutiveControlWrites: Int = 0
    private var closed: Boolean = false

    fun requestHeartbeat(timestampEpochMillis: Long) {
        heartbeatTimestampEpochMillis.set(timestampEpochMillis)
        heartbeatPending.set(true)
        writerWakeup.trySend(Unit)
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
        val frameBytes = estimateControlFrameBytes(frame)
        synchronized(lock) {
            if (closed) return false
            control.push(frame, frameBytes)
        }
        writerWakeup.trySend(Unit)
        return true
    }

    fun enqueueAcpCloseBarrier(frame: EnvironmentControlFrame.AcpBridgeClose): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        val waiters = synchronized(lock) {
            if (closed) return false
            acpData.push(frame, frameBytes)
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

    suspend fun sendAcpChunk(
        frame: EnvironmentControlFrame.AcpStreamChunk,
        isStillOpen: () -> Boolean = { true },
    ): Boolean {
        val frameBytes = estimateControlFrameBytes(frame)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isStillOpen()) return false
            val waiter = synchronized(lock) {
                if (closed || !isStillOpen()) return false
                if (acpData.hasCapacity(frameBytes)) {
                    acpData.push(frame, frameBytes)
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

    suspend fun nextFrameOrNull(): EnvironmentControlFrame? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (heartbeatPending.getAndSet(false)) {
                if (synchronized(lock) { closed }) return null
                return EnvironmentControlFrame.Heartbeat(generation, heartbeatTimestampEpochMillis.get())
            }
            var popped: EnvironmentControlFrame? = null
            var waiters: List<CompletableDeferred<Unit>> = emptyList()
            val isClosed = synchronized(lock) {
                if (closed) {
                    true
                } else {
                    val takeAcp = acpData.queue.isNotEmpty() && (
                        control.queue.isEmpty() || consecutiveControlWrites >= MaxConsecutiveControlBeforeAcpTurn
                    )
                    when {
                        takeAcp -> {
                            popped = acpData.pop()
                            consecutiveControlWrites = 0
                            waiters = acpData.drainWaiters()
                        }
                        control.queue.isNotEmpty() -> {
                            popped = control.pop()
                            consecutiveControlWrites = if (acpData.queue.isNotEmpty()) consecutiveControlWrites + 1 else 0
                            waiters = control.drainWaiters()
                        }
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
            for (item in control.queue) {
                (item.frame as? EnvironmentControlFrame.DispatchCall)?.let { unsentCallIds += it.callId }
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

    private suspend fun awaitLaneCapacity(lane: BoundedLane, frameBytes: Long): Boolean {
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

    private suspend fun awaitWaiter(lane: BoundedLane, waiter: CompletableDeferred<Unit>) {
        try {
            waiter.await()
        } catch (cancel: CancellationException) {
            synchronized(lock) { lane.waiters.remove(waiter) }
            throw cancel
        }
    }
}

internal fun estimateControlFrameBytes(frame: EnvironmentControlFrame): Long = when (frame) {
    is EnvironmentControlFrame.AcpStreamChunk -> frame.dataBase64.length.toLong() + 128L
    is EnvironmentControlFrame.DispatchCall -> {
        val envBytes = frame.injectedEnv.entries.sumOf { (k, v) -> k.length.toLong() + v.length.toLong() + 8L }
        val opBytes = when (val op = frame.operation) {
            is EnvironmentOperation.ApplyPatch -> op.patch.length.toLong() + op.workingDirectory.length.toLong()
            is EnvironmentOperation.InvokeEnvironmentHook -> op.payloadJson.length.toLong() + op.command.length.toLong()
            is EnvironmentOperation.SpawnTerminal -> op.command.length.toLong() + op.workingDirectory.length.toLong()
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
            frame.environment.entries.sumOf { (k, v) -> k.length.toLong() + v.length.toLong() + 8L } + 128L)
            .coerceAtLeast(256L)
    else -> 256L
}

internal class LiveAgentSession(
    val environmentId: EnvironmentId,
    val tokenId: String,
    val generation: ConnectionGeneration,
    val kodexHome: String,
    val wsSession: DefaultWebSocketServerSession,
    val outgoing: AgentSessionOutgoing = AgentSessionOutgoing(generation),
    @Volatile var lastActivityEpochMillis: Long,
    @Volatile var sessionJob: Job? = null,
    @Volatile var closed: Boolean = false,
) {
    @Volatile var disconnect: EnvironmentDisconnect? = null
    val pendingCalls: MutableMap<ExecutionCallId, PendingCallHandle> = mutableMapOf()
    // Accessed only under the hub state lock.
    val acpBridges: MutableMap<String, EnvironmentAcpTransport> = mutableMapOf()
    var stdioSync: EnvironmentControlFrame.McpStdioConfigSync? = null
    var stdioStates: Map<String, RemoteStdioMcpState> = emptyMap()
}

internal suspend fun EnvironmentConnectionHub.runAgentWebSocketSession(
    session: DefaultWebSocketServerSession,
    tokenContext: AuthenticatedTokenContext,
) {
    val firstRead = withTimeoutOrNull(HandshakeTimeoutMillis) {
        session.incoming.receiveCatching()
    }
    val firstFrame = firstRead?.getOrNull()
    if (firstFrame !is Frame.Text) {
        val reason = when {
            firstRead == null -> "Timed out after ${HandshakeTimeoutMillis}ms waiting for agent_hello."
            firstFrame == null -> listOfNotNull(
                "Connection ended before agent_hello.",
                readWebSocketCloseDiagnostic(session),
                firstRead.exceptionOrNull()?.let { "Transport failure: ${it.businessDiagnostic()}" },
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
    val wsConverter = session.converter ?: DefaultEnvironmentWsConverter
    val expectedProtocolVersion = CloudBackendBuildInfo.version
    val mismatchedVersion = mismatchedAgentHelloProtocolVersion(firstFrame.readText(), expectedProtocolVersion)
    if (mismatchedVersion != null) {
        sendHandshakeRejection(
            session,
            HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
            unsupportedProtocolMessage(mismatchedVersion, expectedProtocolVersion),
        )
        return
    }
    val decodedFirst = try {
        wsConverter.deserialize<EnvironmentControlFrame>(firstFrame)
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
            val isRevoked = withContext(tokenStore.ioDispatcher) {
                tokenStore.isEnvironmentRevoked(hello.environmentId)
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

            withContext(tokenStore.ioDispatcher) {
                tokenStore.upsertEnvironment(
                    environmentId = hello.environmentId,
                    displayName = hello.displayName,
                    osPlatform = hello.osPlatform,
                    hostname = hello.hostname,
                )
                if (hello.discoveredShells.isNotEmpty() || hello.hostDefaultShell != null) {
                    tokenStore.syncAutoDetectedShells(
                        environmentId = hello.environmentId,
                        discoveredShells = hello.discoveredShells,
                        hostDefaultShell = hello.hostDefaultShell,
                    )
                }
            }
            val revokedAfterUpsert = withContext(tokenStore.ioDispatcher) {
                tokenStore.isEnvironmentRevoked(hello.environmentId)
            }
            if (revokedAfterUpsert) {
                sendHandshakeRejection(
                    session = session,
                    code = HandshakeErrorCode.ENVIRONMENT_REVOKED,
                    message = "Environment '${hello.environmentId}' has been revoked.",
                )
                return@withLock null
            }

            val nextGeneration = synchronized(stateLock) {
                allocateNextGenerationLocked(hello.environmentId)
            }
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
                session.sendOutboundControlFrame(welcome)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                wsSessionLogger.warn(error.forDiagnosticLog()) {
                    "Could not send BackendWelcome to '${hello.environmentId}' generation=${nextGeneration.value}."
                }
                return@withLock null
            }

            val nowMs = clock.now().toEpochMilliseconds()
            markHeartbeatPersistedAt(hello.environmentId, nowMs)
            val created = LiveAgentSession(
                environmentId = hello.environmentId,
                tokenId = tokenContext.tokenId,
                generation = nextGeneration,
                kodexHome = hello.kodexHome,
                wsSession = session,
                lastActivityEpochMillis = nowMs,
                sessionJob = loopJob,
            )
            val previousSession = synchronized(stateLock) {
                val prev = liveSessions[hello.environmentId]
                liveSessions[hello.environmentId] = created
                publishedSession = created
                stdioMcp.connectedLocked(created)
                prev
            }
            if (previousSession != null) {
                detachSession(previousSession, DisconnectReason.GenerationSuperseded)
            }
            withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
            created
        } ?: return

        withContext(loopJob) {
            coroutineScope {
                val writerJob = launch {
                    try {
                        while (true) {
                            val outgoingFrame = admittedSession.outgoing.nextFrameOrNull() ?: break
                            session.sendOutboundControlFrame(outgoingFrame)
                        }
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw cancelled
                        transportFailure = cancelled
                        wsSessionLogger.warn(cancelled.forDiagnosticLog()) {
                            "Outbound WebSocket write aborted for '${admittedSession.environmentId}' " +
                                "generation=${admittedSession.generation.value}."
                        }
                        withContext(NonCancellable) {
                            detachSession(
                                admittedSession,
                                DisconnectReason.SocketClosed,
                                "Outbound WebSocket write aborted: ${cancelled.businessDiagnostic()}",
                            )
                        }
                    } catch (failure: Exception) {
                        transportFailure = failure
                        wsSessionLogger.warn(failure.forDiagnosticLog()) {
                            "Outbound WebSocket write failed for '${admittedSession.environmentId}' " +
                                "generation=${admittedSession.generation.value}."
                        }
                        withContext(NonCancellable) {
                            detachSession(
                                admittedSession,
                                DisconnectReason.SocketClosed,
                                "Outbound WebSocket write failed: ${failure.businessDiagnostic()}",
                            )
                        }
                    }
                }
                val watchdogJob = launchSessionHeartbeatWatchdog(this@runAgentWebSocketSession, admittedSession)
                try {
                    processIncomingAgentFrames(this@runAgentWebSocketSession, session, wsConverter, admittedSession)
                } finally {
                    writerJob.cancel()
                    watchdogJob.cancel()
                }
            }
        }
    } catch (cancel: CancellationException) {
        val current = publishedSession
        if (current?.closed == false) transportFailure = cancel.cause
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
                        transportFailure?.let { "Transport failure: ${it.businessDiagnostic()}" },
                    ).joinToString(" ").ifBlank { "WebSocket ended without a close reason." }
                    val disconnect = EnvironmentDisconnect(DisconnectReason.SocketClosed, details)
                    val failure = transportFailure
                    if (failure == null) {
                        wsSessionLogger.debug { disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic() }
                    } else {
                        wsSessionLogger.warn(failure.forDiagnosticLog()) {
                            disconnect.describe(current.environmentId, current.generation).singleLineDiagnostic()
                        }
                    }
                    detachSession(current, disconnect.reason, disconnect.details)
                }
                try {
                    withContext(tokenStore.ioDispatcher) { refreshEnvironments() }
                } catch (failure: Exception) {
                    wsSessionLogger.warn(failure.forDiagnosticLog()) { "Could not refresh environment inventory after disconnect." }
                }
            }
        }
        loopJob.cancel()
    }
}

private suspend fun readWebSocketCloseDiagnostic(session: DefaultWebSocketServerSession): String? =
    try {
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) { session.closeReason.await() }?.let(::describeWebSocketClose)
    } catch (failure: Exception) {
        if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
        "Could not read WebSocket close reason: ${failure.businessDiagnostic()}"
    }

internal fun describeWebSocketClose(close: CloseReason): String =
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

private fun CoroutineScope.launchSessionHeartbeatWatchdog(
    hub: EnvironmentConnectionHub,
    newSession: LiveAgentSession,
): Job = launch {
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
    hub: EnvironmentConnectionHub,
    session: DefaultWebSocketServerSession,
    wsConverter: WebsocketContentConverter,
    receivingSession: LiveAgentSession,
) {
    for (frame in session.incoming) {
        val receivedAtMs = hub.clock.now().toEpochMilliseconds()
        receivingSession.lastActivityEpochMillis = receivedAtMs
        if (frame !is Frame.Text) continue
        val controlFrame = try {
            wsConverter.deserialize<EnvironmentControlFrame>(frame)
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
                hub.updateLiveHeartbeatInMemory(receivingSession.environmentId, receivingSession.generation, receivedAtMs)
                if (hub.shouldPersistEnvironmentHeartbeat(receivingSession.environmentId, receivedAtMs)) {
                    val heartbeatInstant = Instant.fromEpochMilliseconds(receivedAtMs)
                    launch(hub.tokenStore.ioDispatcher) {
                        try {
                            hub.tokenStore.updateEnvironmentHeartbeat(receivingSession.environmentId, heartbeatInstant)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            wsSessionLogger.warn(failure.forDiagnosticLog()) {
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
                val completion = synchronized(hub.stateLock) {
                    if (receivingSession.closed ||
                        hub.liveSessions[receivingSession.environmentId] !== receivingSession ||
                        controlFrame.generation != receivingSession.generation
                    ) {
                        return@synchronized null
                    }
                    val handle = receivingSession.pendingCalls[controlFrame.callId]
                    if (handle == null ||
                        handle.ownerSession !== receivingSession ||
                        handle.generation != controlFrame.generation
                    ) {
                        return@synchronized null
                    }
                    receivingSession.pendingCalls.remove(controlFrame.callId)
                    val terminalState = outcomeToRemoteCallState(controlFrame.outcome)
                    handle to terminalState
                }
                if (completion == null) {
                    wsSessionLogger.warn {
                        "Dropping stale, forged, or duplicate CallResult callId=${controlFrame.callId} " +
                            "generation=${controlFrame.generation} env='${receivingSession.environmentId}'"
                    }
                } else {
                    val (handle, terminalState) = completion
                    handle.deferred.complete(terminalState)
                }
            }

            is EnvironmentControlFrame.McpStdioStatePush -> hub.stdioMcp.accept(receivingSession, controlFrame)
            is EnvironmentControlFrame.AcpStreamChunk -> hub.acceptAcpChunk(receivingSession, controlFrame)
            is EnvironmentControlFrame.AcpBridgeStatePush -> hub.acceptAcpState(receivingSession, controlFrame)

            is EnvironmentControlFrame.AgentHello,
            is EnvironmentControlFrame.BackendWelcome,
            is EnvironmentControlFrame.HandshakeRejected,
            is EnvironmentControlFrame.DispatchCall,
            is EnvironmentControlFrame.CancelCall,
            is EnvironmentControlFrame.McpStdioConfigSync,
            is EnvironmentControlFrame.AcpBridgeOpen,
            is EnvironmentControlFrame.AcpBridgeClose,
            -> wsSessionLogger.warn {
                "Ignoring unexpected control frame ${controlFrame::class.simpleName} " +
                    "from '${receivingSession.environmentId}' generation=${receivingSession.generation}"
            }
        }
    }
}

private fun outcomeToRemoteCallState(outcome: EnvironmentCallOutcome): RemoteCallState = when (outcome) {
    is EnvironmentCallOutcome.Succeeded -> RemoteCallState.Succeeded(outcome.result)
    is EnvironmentCallOutcome.ToolError -> RemoteCallState.FailedToolError(
        outcome.message.protectEnvironmentDiagnostic(),
        outcome.code?.protectEnvironmentDiagnostic(),
    )
    is EnvironmentCallOutcome.Cancelled -> RemoteCallState.CancelledByBackend(outcome.reason?.protectEnvironmentDiagnostic())
}

internal suspend fun closeLiveSession(
    live: LiveAgentSession,
    closeReason: CloseReason,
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
        wsSessionLogger.debug(failure.forDiagnosticLog()) {
            "Could not send WebSocket close to '${live.environmentId}' generation=${live.generation.value}."
        }
    }
    live.sessionJob?.cancel(CancellationException("Environment session closed (${closeReason.message})"))
}

private suspend fun sendHandshakeRejection(
    session: DefaultWebSocketServerSession,
    code: HandshakeErrorCode,
    message: String,
) {
    wsSessionLogger.debug { "Rejecting environment handshake (${code.name}): ${message.singleLineDiagnostic()}" }
    try {
        val frame: EnvironmentControlFrame = EnvironmentControlFrame.HandshakeRejected(code = code, message = message)
        session.sendOutboundControlFrame(frame)
        withTimeoutOrNull(CloseHandshakeTimeoutMillis) {
            session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, code.name))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        wsSessionLogger.debug(failure.forDiagnosticLog()) { "Could not send environment handshake rejection (${code.name})." }
    }
}

private suspend fun DefaultWebSocketServerSession.sendOutboundControlFrame(frame: EnvironmentControlFrame) {
    if (converter != null) {
        sendSerialized<EnvironmentControlFrame>(frame)
    } else {
        send(DefaultEnvironmentWsConverter.serialize(Charsets.UTF_8, typeInfo<EnvironmentControlFrame>(), frame))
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
