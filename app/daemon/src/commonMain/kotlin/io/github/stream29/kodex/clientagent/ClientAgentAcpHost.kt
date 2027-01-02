package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpAttachFailure
import io.github.stream29.kodex.acp.contract.AcpCompactPromptParts
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpFencedPromptOutcome
import io.github.stream29.kodex.acp.contract.AcpMethodPrompt
import io.github.stream29.kodex.acp.contract.AcpMethodSetConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptNotAttemptedException
import io.github.stream29.kodex.acp.contract.AcpRpcException
import io.github.stream29.kodex.acp.contract.AcpV1Bridge
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import io.github.stream29.kodex.acp.contract.AcpWriteKind
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.acpConfigWriteParams
import io.github.stream29.kodex.acp.contract.acpPromptWriteParams
import io.github.stream29.kodex.acp.contract.acpWriteContentSha256
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.clientagent.DaemonAcpAcquisition.Lease
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpCallObservation
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalByteAssembler
import io.github.stream29.kodex.env.protocol.AcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalEventJson
import io.github.stream29.kodex.env.protocol.AcpLocalLeaseOrigin
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpPromptAdmission
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalEventBytes
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeCloseTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.env.protocol.encodeAcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.encodeAcpRawChunks
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable
import io.github.stream29.kodex.mcp.contract.McpDiagnosticTail
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.NativeProcessTeardownKind
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessRollbackUnconfirmed
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kotlincrypto.hash.sha2.SHA256

private val AcpHostLogger = KotlinLogging.logger {}

internal const val DefaultAcpStdinQueueMaxFrames: Int = 64
internal const val DefaultAcpStdinQueueMaxBytes: Long = 4L * 1024L * 1024L
private const val StdinCloseDrainTimeoutMillis: Long = 2_000L
internal const val DefaultPostExitPipeDrainTimeoutMillis: Long = 1_000L
private const val MaxRetainedLocalAcquireResults: Int = 64
private const val MaxRetainedLocalConfigResults: Int = 32
private const val WorstCasePromptRpcId: Int = Int.MAX_VALUE
private const val EventBatchReserveBytes: Int = 256

/**
 * Per-bridge monotonic d2c credit window enforcing `sentChunks - ackedChunks <= windowChunks`.
 *
 * `recordAck` and `close` never suspend on I/O or permits; `awaitAndConsumePermit` suspends only
 * inside the bridge's own stdout pump coroutine without holding host or WebSocket send locks.
 */
internal class StdoutCreditWindow(
    private val windowChunks: Int = AcpStreamCreditWindowChunks,
) {
    init {
        require(windowChunks > 0) { "ACP stdout credit window must be positive, got $windowChunks." }
    }

    private val lock = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var sentChunks: Long = 0L
    private var ackedChunks: Long = 0L
    private var closed: Boolean = false

    suspend fun recordAck(acked: Long) {
        if (acked <= 0L) return
        val advanced = lock.withLock {
            if (closed || acked <= ackedChunks) return@withLock false
            ackedChunks = acked
            true
        }
        if (advanced) wakeup.trySend(Unit)
    }

    suspend fun awaitAndConsumePermit(): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            val outcome = lock.withLock {
                when {
                    closed -> -1
                    sentChunks - ackedChunks < windowChunks.toLong() -> {
                        sentChunks += 1L
                        1
                    }
                    else -> 0
                }
            }
            when (outcome) {
                1 -> return true
                -1 -> return false
            }
            if (wakeup.receiveCatching().isClosed) return false
        }
    }

    suspend fun close() {
        lock.withLock {
            if (closed) return
            closed = true
        }
        wakeup.close()
    }

    internal suspend fun snapshotForTest(): Triple<Long, Long, Boolean> = lock.withLock {
        Triple(sentChunks, ackedChunks, closed)
    }
}

/**
 * Owns process admission, pipes and confirmed retirement for both transparent and local ACP.
 * The WebSocket dispatcher still submits only transparent opens.
 */
internal class ClientAgentAcpHost(
    daemonScope: CoroutineScope,
    private val processClient: ProcessClient = daemonScope.ProcessClient(),
    private val maxStdinQueuedFrames: Int = DefaultAcpStdinQueueMaxFrames,
    private val maxStdinQueuedBytes: Long = DefaultAcpStdinQueueMaxBytes,
    private val stdoutCreditWindowChunks: Int = AcpStreamCreditWindowChunks,
    private val postExitPipeDrainTimeoutMillis: Long = DefaultPostExitPipeDrainTimeoutMillis,
) {
    private data class LocalLaunchSpec(
        val generation: ConnectionGeneration,
        val bridgeId: String,
        val command: String,
        val args: List<String>,
        val environment: Map<String, String>,
    )

    private data class SessionBinding(
        val generation: ConnectionGeneration,
        val isAccepting: () -> Boolean,
        val sendControl: suspend (EnvironmentControlFrame) -> Unit,
    ) {
        fun canAccept(): Boolean = isAccepting()
    }

    private sealed interface StdinEvent {
        class Data(val bytes: ByteArray, val flushed: CompletableDeferred<Unit>? = null) : StdinEvent
        data object GracefulClose : StdinEvent
        data object Aborted : StdinEvent
    }

    private enum class StdinEnqueueResult {
        Enqueued,
        Closed,
        Full,
    }

    private class BoundedStdinQueue(
        private val maxFrames: Int,
        private val maxBytes: Long,
    ) {
        private val lock = Mutex()
        private val queue = ArrayDeque<StdinEvent.Data>()
        private var queuedBytes: Long = 0L
        private var gracefulCloseRequested: Boolean = false
        private var aborted: Boolean = false
        private val wakeup = Channel<Unit>(Channel.CONFLATED)

        suspend fun tryEnqueue(chunk: StdinEvent.Data): StdinEnqueueResult {
            val result = lock.withLock {
                if (aborted || gracefulCloseRequested) return@withLock StdinEnqueueResult.Closed
                val size = chunk.bytes.size.toLong()
                val hasCapacity = queue.isEmpty() || (queue.size < maxFrames && size <= maxBytes - queuedBytes)
                if (!hasCapacity) return@withLock StdinEnqueueResult.Full
                queue.addLast(chunk)
                queuedBytes += size
                StdinEnqueueResult.Enqueued
            }
            if (result == StdinEnqueueResult.Enqueued) wakeup.trySend(Unit)
            return result
        }

        suspend fun writeAndFlush(bytes: ByteArray) {
            val flushed = CompletableDeferred<Unit>()
            check(tryEnqueue(StdinEvent.Data(bytes, flushed)) == StdinEnqueueResult.Enqueued) {
                "ACP stdin did not accept the write"
            }
            flushed.await()
        }

        suspend fun requestGracefulClose() {
            lock.withLock {
                if (!aborted) gracefulCloseRequested = true
            }
            wakeup.trySend(Unit)
        }

        suspend fun abortAndClear() {
            val receipts = lock.withLock {
                aborted = true
                queuedBytes = 0L
                queue.mapNotNull { it.flushed }.also { queue.clear() }
            }
            wakeup.close()
            receipts.forEach { it.completeExceptionally(IllegalStateException("ACP stdin closed before flush")) }
        }

        suspend fun nextEvent(): StdinEvent {
            while (true) {
                val event = lock.withLock {
                    when {
                        aborted -> StdinEvent.Aborted
                        queue.isNotEmpty() -> {
                            val chunk = queue.removeFirst()
                            queuedBytes -= chunk.bytes.size.toLong()
                            chunk
                        }
                        gracefulCloseRequested -> StdinEvent.GracefulClose
                        else -> null
                    }
                }
                if (event != null) return event
                if (wakeup.receiveCatching().isClosed) return StdinEvent.Aborted
            }
        }
    }

    private sealed interface BridgeStopSignal {
        data class ProtocolFailure(val reason: String) : BridgeStopSignal
        data object RemoteClose : BridgeStopSignal
        data object SessionDetached : BridgeStopSignal
    }

    private data class ProcessExitObservation(
        val code: Int?,
        val failure: Throwable? = null,
    )

    private data class StdoutPumpResult(
        val cleanEof: Boolean,
        val error: String? = null,
    )

    private data class StdoutPipeReadState(
        val inPipeRead: Boolean = false,
        val readEpoch: Long = 0L,
    )

    private sealed interface StdoutDrainOutcome {
        data class Completed(val result: StdoutPumpResult) : StdoutDrainOutcome
        data class Stopped(val signal: BridgeStopSignal) : StdoutDrainOutcome
        data object TimedOutInPipeRead : StdoutDrainOutcome
    }

    private sealed interface StderrDrainOutcome {
        data class Completed(val error: String?) : StderrDrainOutcome
        data class Stopped(val signal: BridgeStopSignal) : StderrDrainOutcome
        data object TimedOut : StderrDrainOutcome
    }

    private sealed interface BridgeRunOutcome {
        data class Stopped(val signal: BridgeStopSignal) : BridgeRunOutcome
        data class ProcessExited(val observation: ProcessExitObservation) : BridgeRunOutcome
    }

    private class ManagedBridge(
        val generation: ConnectionGeneration,
        val bridgeId: String,
        val session: ProcessSession,
        val lifecycle: Job,
        val secrets: List<String>,
        val stdinQueue: BoundedStdinQueue,
        val owner: DaemonAcpOwner,
    ) {
        val stderrTail = McpDiagnosticTail()
        val stopSignal = CompletableDeferred<BridgeStopSignal>()
        val local = DaemonAcpTransport(bridgeId, generation, stdinQueue::writeAndFlush) {
            stopSignal.complete(BridgeStopSignal.ProtocolFailure("Local ACP protocol closed"))
        }
        val stdoutPipeReadState = MutableStateFlow(StdoutPipeReadState())

        fun enterStdoutPipeRead() {
            val prev = stdoutPipeReadState.value
            stdoutPipeReadState.value = StdoutPipeReadState(inPipeRead = true, readEpoch = prev.readEpoch + 1L)
        }

        fun exitStdoutPipeRead() {
            val prev = stdoutPipeReadState.value
            stdoutPipeReadState.value = StdoutPipeReadState(inPipeRead = false, readEpoch = prev.readEpoch)
        }
    }

    private val hostScope = daemonScope.supervisorChildScope()
    private val mutex = Mutex()
    private val sessionTransition = Mutex()
    private val bridges = linkedMapOf<String, ManagedBridge>()
    private val opening = mutableMapOf<String, Job>()
    // Removing an opening or a bridge only claims teardown. Its process may still be alive.
    private val lifecycles = mutableMapOf<String, Job>()
    // A failed start can leave resources without returning a session. Such a barrier
    // has no exit observer and cannot be cleared by a close retry or a new connection.
    private val unconfirmed = mutableMapOf<String, Deferred<Int>?>()
    private val closing = mutableMapOf<String, Job>()
    // The slot outlives the pipes: even an idle eviction must not grant a new process
    // until the original invocation has gone through the Terminated barrier.
    private data class LocalAcquirePreparation(
        val command: String,
        val args: List<String>,
        val systemPromptAppend: String?,
        val isReuse: Boolean,
        val externalSessionId: String?,
        val reuseAttachmentGeneration: Long?,
        val newSessionHistorySha256: String?,
    )

    private data class SettledConfigWrite(
        val binding: AcpCallBinding,
        val configId: String,
        val value: String,
        val step: AcpWriteStep,
        val outcome: AcpLocalConfigOutcome,
    ) {
        fun matches(frame: EnvironmentControlFrame.AcpLocalConfigWrite): Boolean =
            binding == frame.binding && configId == frame.configId && value == frame.value && step == frame.step
    }

    private data class ActiveConfigJob(
        val binding: AcpCallBinding,
        val configId: String,
        val value: String,
        val step: AcpWriteStep,
        val job: Job,
    ) {
        fun matches(frame: EnvironmentControlFrame.AcpLocalConfigWrite): Boolean =
            binding == frame.binding && configId == frame.configId && value == frame.value && step == frame.step
    }

    private class StagedPromptSlot(
        val stageId: String,
        val attachmentGeneration: Long,
        val assembler: AcpLocalByteAssembler = AcpLocalByteAssembler(MaxAcpLocalStagePayloadBytes),
    ) {
        var lastChunkSeq: Long = 0L
        var binding: AcpCallBinding? = null
        var combinedParts: JsonArray? = null
        var expectedParams: JsonObject? = null
        var step: AcpWriteStep? = null
        var prefixSnapshot: List<String> = emptyList()
        var lineBytes: Int = 0
        var failed: Boolean = false
    }

    private class ActivePromptSlot(
        val binding: AcpCallBinding,
        val stageId: String,
        val step: AcpWriteStep,
        val activeCall: ActiveLocalAcpCall,
        val creditWindow: StdoutCreditWindow = StdoutCreditWindow(AcpStreamCreditWindowChunks),
    ) {
        val isCompact: Boolean get() = step.kind == AcpWriteKind.Compact
        var job: Job? = null
        var wireSendEntered: Boolean = false
        var terminalSent: Boolean = false
        val inFlightCancelAcks: MutableList<CompletableDeferred<Unit>> = mutableListOf()
    }

    private class LocalAcquireSlot(
        val call: AcpCallIdentity,
        val mode: AcpLocalAcquireMode,
        val preparation: LocalAcquirePreparation,
        val binding: SessionBinding,
    ) {
        val admission: AcpPromptAdmission<LocalAcquirePreparation> =
            AcpPromptAdmission(call, preparation).apply {
                check(recordFirstAdmission(call, preparation) == AcpCallObservation.Recorded)
            }
        var job: Job? = null
        var lease: Lease? = null
        var result: AcpLocalAcquireOutcome? = null
        var released: Boolean = false
        var retireAfterUse: Boolean = false
        var staged: StagedPromptSlot? = null
        var activePrompt: ActivePromptSlot? = null
        var authorizedStageId: String? = null
        var authorizedBinding: AcpCallBinding? = null
        var authorizedStep: AcpWriteStep? = null
        val configJobs: MutableMap<String, ActiveConfigJob> = mutableMapOf()
        val settledConfigOps: LinkedHashMap<String, SettledConfigWrite> = linkedMapOf()
        val settledConfigByStep: LinkedHashMap<AcpWriteStep, SettledConfigWrite> = linkedMapOf()
    }

    private val localOwners = mutableMapOf<AgentId, DaemonAcpOwner>()
    private val localAcquires = linkedMapOf<ExecutionCallId, LocalAcquireSlot>()
    private val activeProbes = mutableMapOf<String, Job>()
    private var lastAttachment = 0L
    private var activeSession: SessionBinding? = null

    // A pipe cleanup failure is not evidence either way. A later successful exit
    // observation can still discharge the barrier; failed observations cannot.
    private fun forgetConfirmedExits() {
        unconfirmed.entries.removeAll { (_, exit) -> exit != null && exit.isCompleted && !exit.isCancelled }
    }

    suspend fun attachSession(
        generation: ConnectionGeneration,
        sendControl: suspend (EnvironmentControlFrame) -> Unit,
        isAccepting: () -> Boolean = { true },
    ) = sessionTransition.withLock {
        val different = mutex.withLock { activeSession?.generation != generation }
        if (different) drainSession()
        mutex.withLock {
            check(localOwners.isEmpty()) { "Cannot rebind a generation with local ACP owners" }
            forgetConfirmedExits()
            check(unconfirmed.isEmpty()) { "Previous ACP process termination was not confirmed." }
            activeSession = SessionBinding(generation, isAccepting, sendControl)
        }
    }

    suspend fun detachSession(generation: ConnectionGeneration) = sessionTransition.withLock {
        if (mutex.withLock { activeSession?.generation == generation }) drainSession()
    }

    private suspend fun drainSession() = withContext(NonCancellable) {
        val (toClose, jobs, promptClosers) = mutex.withLock {
            activeSession = null
            localOwners.values.forEach { it.retire() }
            opening.clear()
            val probeJobs = activeProbes.values.toList()
            activeProbes.clear()
            val slotJobs = localAcquires.values.flatMap { slot ->
                slot.admission.seal(slot.call)
                listOfNotNull(slot.job, slot.activePrompt?.job) + slot.configJobs.values.map { it.job }
            }
            val closers = localAcquires.values.mapNotNull { slot ->
                slot.staged?.assembler?.reset()
                slot.staged = null
                slot.activePrompt
            }
            Triple(takeBridges(), lifecycles.values + closing.values + slotJobs + probeJobs, closers)
        }
        promptClosers.forEach {
            it.creditWindow.close()
            it.activeCall.updates.abortAndClear()
        }
        toClose.forEach { stopClaimedBridge(it, BridgeStopSignal.SessionDetached) }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        mutex.withLock {
            lifecycles.clear()
            closing.clear()
            localAcquires.clear()
            localOwners.clear()
        }
    }

    suspend fun cancelOpenings(generation: ConnectionGeneration) {
        val toCancel = mutex.withLock {
            if (activeSession?.generation != generation) return@withLock emptyList()
            takeOpenings() + localAcquires.values.mapNotNull { slot ->
                if (slot.call.generation == generation && slot.lease == null && slot.job?.isActive == true) slot.job else null
            }
        }
        toCancel.forEach { it.cancel() }
    }

    suspend fun hasLiveBridge(generation: ConnectionGeneration, bridgeId: String): Boolean =
        mutex.withLock {
            val managed = bridges[bridgeId] ?: return@withLock false
            activeSession?.generation == generation && isCurrent(managed.owner)
        }

    suspend fun handleLocalProbe(frame: EnvironmentControlFrame.AcpLocalProbe) {
        val binding = mutex.withLock {
            val current = activeSession ?: return
            if (current.generation != frame.generation || !current.canAccept() || !hostScope.isActive) return
            if (frame.probeId in activeProbes) return
            val job = hostScope.launch(start = CoroutineStart.LAZY) {
                runLocalProbe(current, frame)
            }
            activeProbes[frame.probeId] = job
            current to job
        }
        binding.second.start()
    }

    private suspend fun runLocalProbe(binding: SessionBinding, frame: EnvironmentControlFrame.AcpLocalProbe) {
        val self = checkNotNull(currentCoroutineContext()[Job])
        val secrets = collectAcpDiagnosticSecrets(frame.args, emptyMap())
        val executable = redactMcpDiagnostic(frame.command, secrets)
        val totalTimeout = frame.timeoutMillis.coerceIn(1L, MaxAcpLocalProbeTimeoutMillis).milliseconds
        var processSession: ProcessSession? = null
        var transport: DaemonAcpTransport? = null
        var bridge: AcpV1Bridge? = null
        var stdinQueue: BoundedStdinQueue? = null
        val stderrTail = McpDiagnosticTail()
        val outcome: AcpLocalProbeOutcome = try {
            withTimeoutOrNull(totalTimeout) {
                val scrubbedEnv = mapOf(
                    "KODEX_AGENT_TOKEN" to "",
                    "KODEX_AGENT_ID" to "",
                    "KODEX_BACKEND_URL" to "",
                    "KODEX_BACKEND_TOKEN" to "",
                    "KODEX_INVOCATION_ID" to "",
                )
                val session = processClient.start(
                    ProcessCommand(executable = frame.command, arguments = frame.args, environment = scrubbedEnv),
                ).also { processSession = it }
                val queue = BoundedStdinQueue(maxStdinQueuedFrames, maxStdinQueuedBytes).also { stdinQueue = it }
                coroutineScope {
                    val stdinJob = launch {
                        while (true) {
                            when (val event = queue.nextEvent()) {
                                is StdinEvent.Data -> {
                                    try {
                                        val buffer = Buffer().apply { write(event.bytes) }
                                        session.stdin.write(buffer, buffer.size)
                                        session.stdin.flush()
                                        event.flushed?.complete(Unit)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        event.flushed?.completeExceptionally(failure)
                                        return@launch
                                    }
                                }
                                StdinEvent.GracefulClose -> {
                                    runCatching { session.stdin.close() }
                                    return@launch
                                }
                                StdinEvent.Aborted -> return@launch
                            }
                        }
                    }
                    val stderrJob = launch {
                        val buf = Buffer()
                        try {
                            while (true) {
                                val n = session.stderr.readAtMostTo(buf, 8192L)
                                if (n == -1L) break
                                if (n > 0L) stderrTail.append(buf.readByteArray(n.toInt()))
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Best-effort diagnostic drain.
                        }
                    }
                    val localTransport = DaemonAcpTransport(
                        bridgeId = "probe:${frame.probeId}",
                        generation = frame.generation,
                        writeAndFlush = queue::writeAndFlush,
                        abort = { },
                    ).also { transport = it }
                    val localBridge = localTransport.start(this, null).also { bridge = it }
                    val stdoutJob = launch {
                        val buf = Buffer()
                        try {
                            while (true) {
                                val n = session.stdout.readAtMostTo(buf, AcpStreamMaxChunkBytes.toLong())
                                if (n == -1L) {
                                    localTransport.finishOutput()
                                    break
                                }
                                if (n > 0L) {
                                    val bytes = buf.readByteArray()
                                    if (bytes.isNotEmpty()) localTransport.accept(bytes)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            localTransport.closeUrgently()
                        }
                    }
                    try {
                        localBridge.ensureInitialized()
                        val opened = localBridge.newSession(frame.cwd)
                        val isAgy = isAgyCommand(frame.command)
                        val observed = localBridge.observedConfigOptions(opened.externalSessionId) ?: opened.configOptions
                        val emptyAgy = isAgy && observed.lastOrNull { it.id == "model" }?.options.orEmpty().none { it.value.isNotBlank() }
                        val closeOk = try {
                            withTimeoutOrNull(MaxAcpLocalProbeCloseTimeoutMillis.milliseconds) {
                                localBridge.closeSession(opened.externalSessionId)
                                true
                            } == true
                        } catch (cancelled: CancellationException) {
                            if (!currentCoroutineContext().isActive) throw cancelled
                            false
                        } catch (_: Exception) {
                            false
                        }
                        if (!closeOk) localBridge.closeWithCause(urgent = true)
                        if (emptyAgy) {
                            AcpLocalProbeOutcome.EmptyAgyCatalog(
                                "ACP client '$executable' reported an empty AGY model catalog.",
                            )
                        } else {
                            AcpLocalProbeOutcome.Succeeded(observed)
                        }
                    } finally {
                        withContext(NonCancellable) {
                            queue.abortAndClear()
                            localBridge.close()
                            stdinJob.cancel()
                            stdoutJob.cancel()
                            stderrJob.cancel()
                        }
                    }
                }
            } ?: AcpLocalProbeOutcome.TimedOut
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AcpAttachFailure) {
            AcpLocalProbeOutcome.Failed(
                stage = failure.stage,
                message = buildString {
                    append(redactMcpDiagnostic(failure.message.orEmpty(), secrets))
                    stderrTail.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
                },
                retryable = failure.retryable,
            )
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            AcpLocalProbeOutcome.Failed(
                stage = "probe",
                message = buildString {
                    append("Failed probing ACP client '$executable': ")
                    append(formatMcpDiagnostic(failure, secrets))
                    stderrTail.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
                },
                retryable = false,
            )
        } finally {
            withContext(NonCancellable) {
                stdinQueue?.abortAndClear()
                bridge?.close()
                transport?.closeUrgently()
                try {
                    processSession?.close()
                } catch (_: Throwable) {
                    // Continue to closeAndJoin below.
                }
                try {
                    processSession?.closeAndJoin()
                } catch (_: Throwable) {
                    processSession?.exitCode?.let { exit ->
                        mutex.withLock { unconfirmed["probe:${frame.probeId}"] = exit }
                    }
                }
                mutex.withLock {
                    if (activeProbes[frame.probeId] === self) activeProbes.remove(frame.probeId)
                }
            }
        }
        val shouldSend = mutex.withLock { activeSession === binding && binding.canAccept() }
        if (shouldSend) {
            pushLocalFrame(
                binding,
                EnvironmentControlFrame.AcpLocalProbeResult(frame.generation, frame.probeId, outcome),
                secrets,
            )
        }
    }

    private fun reserveOpening(spec: LocalLaunchSpec, owner: DaemonAcpOwner): Job? {
        val binding = activeSession ?: return null
        if (binding.generation != spec.generation || !binding.canAccept() || !hostScope.isActive) return null
        val id = spec.bridgeId
        if (id in lifecycles || id in closing || id in unconfirmed || localOwners.values.any { it.binding.bridgeId == id }) {
            return null
        }
        val job = hostScope.launch(start = CoroutineStart.LAZY) {
            val self = checkNotNull(currentCoroutineContext()[Job])
            try {
                runOpeningBridge(spec, binding, self, owner)
            } finally {
                // Detach and Close must also fence the final Terminated report.
                withContext(NonCancellable) {
                    mutex.withLock { if (lifecycles[id] === self) lifecycles.remove(id) }
                }
            }
        }
        opening[id] = job
        lifecycles[id] = job
        return job
    }

    private suspend fun openLocal(
        spec: LocalLaunchSpec,
        target: DaemonAcpBinding,
        expiresAt: TimeSource.Monotonic.ValueTimeMark,
        externalId: String?,
        newSessionHistory: String?,
    ): DaemonAcpAcquisition {
        val request = spec.copy(args = spec.args.toList(), environment = spec.environment.toMap())
        val owner = DaemonAcpOwner(target.copy(args = target.args.toList()), expiresAt, externalId)
        if (!owner.binding.matches(request.generation, request.bridgeId, request.command, request.args, request.environment) ||
            expiresAt.hasPassedNow() || -expiresAt.elapsedNow() > 12.hours || externalId?.isBlank() == true
        ) return DaemonAcpAcquisition.Stale
        val job = mutex.withLock {
            if (activeSession?.generation != target.host.connectionGeneration) return DaemonAcpAcquisition.Stale
            if (target.host.agentId in localOwners) return DaemonAcpAcquisition.Busy
            val reserved = reserveOpening(request, owner) ?: return DaemonAcpAcquisition.Stale
            localOwners[target.host.agentId] = owner
            reserved
        }
        var delivered = false
        try {
            job.invokeOnCompletion { owner.ready.complete(Unit) }
            job.start()
            val history = newSessionHistory.takeIf { externalId == null }
            val remaining = -expiresAt.elapsedNow()
            val budget = if (isAgyCommand(target.command)) minOf(20.seconds, remaining) else remaining
            val opened = withTimeout(budget) {
                withTimeout(30.seconds) { owner.ready.await() }
                val bridge = mutex.withLock { owner.protocol?.takeIf { isCurrent(owner) } }
                    ?: throw IllegalStateException("ACP process closed before attachment")
                owner.attach(bridge, history)
            }
            currentCoroutineContext().ensureActive()
            return mutex.withLock {
                if (!isCurrent(owner)) return@withLock DaemonAcpAcquisition.Stale
                if (opened == null) return@withLock DaemonAcpAcquisition.ExternalMissing
                check(lastAttachment < Long.MAX_VALUE) { "ACP attachment sequence exhausted" }
                owner.publish(opened, ++lastAttachment, history).also { delivered = it is Lease }
            }
        } finally {
            if (!delivered) withContext(NonCancellable) { mutex.withLock { retireLocal(owner) } }
        }
    }

    /** Hot acquisition never starts a process, refreshes credentials or takes over another call. */
    suspend fun reuseLocal(target: DaemonAcpBinding, externalId: String, attachmentGeneration: Long): DaemonAcpAcquisition {
        val (owner, bridge) = mutex.withLock {
            val session = activeSession
            if (session == null || session.generation != target.host.connectionGeneration || !session.canAccept()) {
                return DaemonAcpAcquisition.Stale
            }
            val owner = localOwners[target.host.agentId] ?: return DaemonAcpAcquisition.NeedsProcess
            if (owner.binding.host != target.host || owner.binding.bridgeId != target.bridgeId) {
                return DaemonAcpAcquisition.Stale
            }
            if (owner.retiring || owner.retireOnRelease || owner.binding != target) {
                return DaemonAcpAcquisition.NeedsProcess
            }
            val bridge = owner.protocol ?: return DaemonAcpAcquisition.Busy
            if (owner.lease != null) return DaemonAcpAcquisition.Busy
            if (!isCurrent(owner)) {
                retireLocal(owner)
                return DaemonAcpAcquisition.NeedsProcess
            }
            val result = owner.reuse(externalId, attachmentGeneration)
            if (result !== DaemonAcpAcquisition.EmptyAgyCatalog) return result
            owner to bridge
        }

        // A hot catalog miss is the first cold attempt, not a failed attempt or a new invocation.
        var delivered = false
        try {
            val opened = withTimeout(minOf(20.seconds, -owner.expiresAt.elapsedNow())) {
                owner.resume(bridge, externalId)
            }
            return mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (!isCurrent(owner) || owner.protocol !== bridge || owner.retireOnRelease || owner.binding != target) {
                    return@withLock DaemonAcpAcquisition.Stale
                }
                check(lastAttachment < Long.MAX_VALUE) { "ACP attachment sequence exhausted" }
                owner.publishResume(externalId, attachmentGeneration, opened, lastAttachment + 1).also {
                    if (it is Lease) {
                        lastAttachment = it.attachmentGeneration
                        delivered = true
                    }
                }
            }
        } finally {
            if (!delivered) withContext(NonCancellable) { mutex.withLock { retireLocal(owner) } }
        }
    }

    /** A changed/deleted launch profile must not interrupt an already admitted snapshot. */
    suspend fun retireLocalAfterUse(target: DaemonAcpBinding) = mutex.withLock {
        val owner = localOwners[target.host.agentId] ?: return@withLock
        if (owner.binding != target || owner.retiring || activeSession?.generation != target.host.connectionGeneration) {
            return@withLock
        }
        if (owner.idle != null) retireLocal(owner) else owner.retireOnRelease = true
    }

    /** Process liveness is independent of configuration reads and never authorizes a prompt. */
    suspend fun hasLiveLocalProcess(host: AgentCliHostKey, bridgeId: String): Boolean = mutex.withLock {
        val owner = localOwners[host.agentId] ?: return@withLock false
        owner.binding.host == host && owner.binding.bridgeId == bridgeId && isCurrent(owner)
    }

    suspend fun handleLocalAcquire(frame: EnvironmentControlFrame.AcpLocalAcquire, expectedEnvironmentId: String) {
        val call = frame.target.call
        val preparation = buildLocalAcquirePreparation(frame)
        var immediateReply: Pair<SessionBinding, AcpLocalAcquireOutcome>? = null
        val jobToStart = mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation || !session.canAccept() || !hostScope.isActive) return
            val existing = localAcquires[call.callId]
            if (existing != null) {
                val obs = existing.admission.lookup(call, preparation)
                immediateReply = when {
                    obs != AcpCallObservation.Duplicate || existing.mode != frame.mode || existing.released ->
                        session to AcpLocalAcquireOutcome.Stale
                    existing.result != null -> session to checkNotNull(existing.result)
                    else -> null
                }
                return@withLock null
            }
            val openMode = frame.mode as? AcpLocalAcquireMode.Open
            val invalidTarget = call.environmentId.value != expectedEnvironmentId ||
                (openMode != null && (
                    openMode.environment["KODEX_AGENT_ID"] != call.agentId.value.toString() ||
                        openMode.environment[KodexInvocationIdEnvironmentVariable] != call.invocationId
                    ))
            if (invalidTarget) {
                immediateReply = session to AcpLocalAcquireOutcome.Stale
                return@withLock null
            }
            pruneSettledLocalAcquiresLocked()
            val slot = LocalAcquireSlot(call, frame.mode, preparation, session)
            localAcquires[call.callId] = slot
            hostScope.launch(start = CoroutineStart.LAZY) {
                runLocalAcquire(slot, frame)
            }.also { slot.job = it }
        }
        immediateReply?.let { (binding, outcome) ->
            pushLocalAcquireResult(binding, EnvironmentControlFrame.AcpLocalAcquireResult(call, outcome), emptyList())
            return
        }
        jobToStart?.start()
    }

    private suspend fun runLocalAcquire(slot: LocalAcquireSlot, frame: EnvironmentControlFrame.AcpLocalAcquire) {
        val call = slot.call
        val target = frame.target
        val binding = DaemonAcpBinding(
            host = AgentCliHostKey(
                agentId = call.agentId,
                invocationId = call.invocationId,
                environmentId = call.environmentId,
                connectionGeneration = call.generation,
                terminalId = null,
            ),
            bridgeId = call.bridgeId,
            clientId = call.clientId,
            cwd = AgentCwd(call.environmentId.value, call.cwd),
            command = target.command,
            args = target.args.toList(),
            systemPromptAppend = target.systemPromptAppend,
        )
        val secrets = collectAcpDiagnosticSecrets(
            args = target.args,
            environment = (frame.mode as? AcpLocalAcquireMode.Open)?.environment.orEmpty(),
        )
        var acquiredLease: Lease? = null
        val outcome: AcpLocalAcquireOutcome = try {
            val result = when (val mode = frame.mode) {
                is AcpLocalAcquireMode.Reuse ->
                    reuseLocal(binding, mode.externalSessionId, mode.attachmentGeneration)
                is AcpLocalAcquireMode.Open -> {
                    val launchSpec = LocalLaunchSpec(
                        generation = call.generation,
                        bridgeId = call.bridgeId,
                        command = target.command,
                        args = target.args.toList(),
                        environment = mode.environment.toMap(),
                    )
                    val expiresAt = TimeSource.Monotonic.markNow() + mode.credentialTtlMillis.milliseconds
                    openLocal(launchSpec, binding, expiresAt, mode.externalSessionId, mode.newSessionHistory)
                }
            }
            when (result) {
                DaemonAcpAcquisition.Busy -> AcpLocalAcquireOutcome.Busy
                DaemonAcpAcquisition.Stale -> AcpLocalAcquireOutcome.Stale
                DaemonAcpAcquisition.NeedsProcess -> AcpLocalAcquireOutcome.NeedsProcess
                DaemonAcpAcquisition.ExternalMissing -> AcpLocalAcquireOutcome.ExternalMissing
                DaemonAcpAcquisition.EmptyAgyCatalog -> AcpLocalAcquireOutcome.EmptyAgyCatalog
                is Lease -> {
                    acquiredLease = result
                    val origin = when (result.origin) {
                        DaemonAcpAcquisition.Origin.Created -> AcpLocalLeaseOrigin.Created
                        DaemonAcpAcquisition.Origin.Restored -> AcpLocalLeaseOrigin.Restored
                        DaemonAcpAcquisition.Origin.Reused -> AcpLocalLeaseOrigin.Reused
                    }
                    AcpLocalAcquireOutcome.Acquired(
                        binding = AcpCallBinding(call, result.attachmentGeneration, result.session.externalSessionId),
                        configOptions = result.session.configOptions,
                        configRev = result.configRev,
                        nativeCompact = result.nativeCompact,
                        origin = origin,
                        systemPromptDelivery = result.session.systemPromptDelivery,
                    )
                }
            }
        } catch (failure: AcpAttachFailure) {
            AcpLocalAcquireOutcome.Failed(
                stage = failure.stage,
                message = redactMcpDiagnostic(failure.message.orEmpty()),
                retryable = failure.retryable,
            )
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            AcpLocalAcquireOutcome.Failed(stage = "timeout", message = "ACP attach timed out", retryable = false)
        } catch (cancelled: CancellationException) {
            val notifyStale = mutex.withLock {
                slot.result = AcpLocalAcquireOutcome.Stale
                slot.released && activeSession === slot.binding && slot.binding.canAccept()
            }
            if (notifyStale) {
                withContext(NonCancellable) {
                    pushLocalAcquireResult(
                        slot.binding,
                        EnvironmentControlFrame.AcpLocalAcquireResult(call, AcpLocalAcquireOutcome.Stale),
                        secrets,
                    )
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            AcpLocalAcquireOutcome.Failed(
                stage = "attach",
                message = formatMcpDiagnostic(failure, secrets),
                retryable = false,
            )
        }

        val (replyOutcome, leaseToRelease) = mutex.withLock {
            when {
                slot.released -> {
                    slot.result = AcpLocalAcquireOutcome.Stale
                    if (acquiredLease != null && slot.retireAfterUse) {
                        localOwners[call.agentId]?.takeIf { it.lease === acquiredLease }?.let { it.retireOnRelease = true }
                    }
                    val notify = if (activeSession === slot.binding && slot.binding.canAccept()) {
                        AcpLocalAcquireOutcome.Stale
                    } else null
                    notify to acquiredLease
                }
                activeSession !== slot.binding || !slot.binding.canAccept() -> null to acquiredLease
                else -> {
                    val boundOk = if (outcome is AcpLocalAcquireOutcome.Acquired) {
                        val recorded = slot.admission.recordAttachment(outcome.binding)
                        recorded == AcpCallObservation.Recorded || recorded == AcpCallObservation.Duplicate
                    } else {
                        true
                    }
                    if (!boundOk) {
                        slot.released = true
                        slot.admission.seal(call)
                        slot.result = AcpLocalAcquireOutcome.Stale
                        AcpLocalAcquireOutcome.Stale to acquiredLease
                    } else {
                        slot.lease = acquiredLease
                        slot.result = outcome
                        outcome to null
                    }
                }
            }
        }
        if (leaseToRelease != null) releaseLocal(leaseToRelease)
        if (replyOutcome != null) {
            val sent = pushLocalAcquireResult(
                slot.binding,
                EnvironmentControlFrame.AcpLocalAcquireResult(call, replyOutcome),
                secrets,
            )
            if (!sent && leaseToRelease == null && acquiredLease != null) {
                withContext(NonCancellable) {
                    val toRelease = mutex.withLock {
                        if (slot.lease === acquiredLease) {
                            slot.lease = null
                            slot.released = true
                            slot.admission.seal(call)
                            acquiredLease
                        } else null
                    }
                    toRelease?.let { releaseLocal(it) }
                }
            }
        }
    }

    suspend fun handleLocalRelease(frame: EnvironmentControlFrame.AcpLocalRelease) {
        val call = frame.call
        var leaseToRelease: Lease? = null
        val jobsToCancel = mutableListOf<Job>()
        var promptToAbort: ActivePromptSlot? = null
        mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation) return
            val slot = localAcquires[call.callId]
            if (slot != null) {
                if (slot.call != call) return
                val held = slot.lease
                if (frame.attachmentGeneration != null && held != null && held.attachmentGeneration != frame.attachmentGeneration) {
                    return
                }
                slot.released = true
                slot.admission.seal(call)
                bridges[call.bridgeId]?.local?.clearWritePermitsForCall(call.callId)
                if (frame.retireAfterUse) slot.retireAfterUse = true
                slot.staged?.assembler?.reset()
                slot.staged = null
                slot.activePrompt?.let { prompt ->
                    promptToAbort = prompt
                    prompt.job?.takeIf { it.isActive }?.let(jobsToCancel::add)
                    if (prompt.wireSendEntered && !prompt.terminalSent) {
                        slot.retireAfterUse = true
                    }
                }
                slot.configJobs.values.map { it.job }.filter { it.isActive }.forEach(jobsToCancel::add)
                if (held != null) {
                    slot.lease = null
                    slot.result = AcpLocalAcquireOutcome.Stale
                    if (slot.retireAfterUse) {
                        localOwners[call.agentId]?.takeIf { it.lease === held }?.let { it.retireOnRelease = true }
                    }
                    leaseToRelease = held
                } else if (slot.job?.isActive == true) {
                    slot.result = AcpLocalAcquireOutcome.Stale
                    slot.job?.let(jobsToCancel::add)
                } else if (frame.retireAfterUse) {
                    retireLocalOwnerLocked(call, frame.attachmentGeneration)
                }
            } else if (frame.retireAfterUse) {
                retireLocalOwnerLocked(call, frame.attachmentGeneration)
            }
        }
        promptToAbort?.let {
            it.creditWindow.close()
            it.activeCall.updates.abortAndClear()
        }
        jobsToCancel.forEach { it.cancel() }
        leaseToRelease?.let { releaseLocal(it) }
    }

    suspend fun handleLocalStageChunk(frame: EnvironmentControlFrame.AcpLocalPromptStageChunk) {
        val call = frame.call
        var immediateOutcome: Pair<SessionBinding, AcpLocalStageOutcome>? = null
        var completeStage: Triple<SessionBinding, StagedPromptSlot, Pair<DaemonAcpOwner, String>>? = null
        var stagedStepIndex = -1L
        var rawComplete: ByteArray? = null
        var secrets: List<String> = emptyList()
        mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation || !session.canAccept()) return
            val slot = localAcquires[call.callId]
            val held = slot?.lease
            val owner = localOwners[call.agentId]
            if (slot == null || slot.call != call || slot.released || held == null || owner == null ||
                !isBindingCurrentLocked(session, slot, owner, held, AcpCallBinding(call, frame.attachmentGeneration, held.session.externalSessionId)) ||
                slot.activePrompt != null || slot.authorizedStageId != null
            ) {
                immediateOutcome = session to AcpLocalStageOutcome.Stale(frame.stageId)
                return@withLock
            }
            if (call.pin.compactCommandId != null) {
                immediateOutcome = session to AcpLocalStageOutcome.Rejected(frame.stageId, "purpose_mismatch", "Native /compact call must not stage prompt parts.", retryable = false)
                return@withLock
            }
            if (slot.configJobs.isNotEmpty()) {
                immediateOutcome = session to AcpLocalStageOutcome.Rejected(frame.stageId, "config_in_flight", "Cannot stage ACP prompt while a config write is in flight.", retryable = false)
                return@withLock
            }
            val nextIndex = nextWriteStepIndexOrNull(slot.admission) ?: run {
                immediateOutcome = session to AcpLocalStageOutcome.Stale(frame.stageId)
                return@withLock
            }
            secrets = collectAcpDiagnosticSecrets(owner.binding.args, emptyMap())
            val existing = slot.staged
            val staged = if (existing == null || existing.stageId != frame.stageId || existing.attachmentGeneration != frame.attachmentGeneration) {
                existing?.assembler?.reset()
                StagedPromptSlot(frame.stageId, frame.attachmentGeneration).also { slot.staged = it }
            } else {
                existing
            }
            if (staged.failed || frame.chunkSeq <= staged.lastChunkSeq) return@withLock
            if (frame.chunkSeq != staged.lastChunkSeq + 1L) {
                staged.failed = true
                staged.assembler.reset()
                slot.staged = null
                immediateOutcome = session to AcpLocalStageOutcome.Rejected(
                    frame.stageId, "chunk_gap", "Expected chunkSeq ${staged.lastChunkSeq + 1L}, got ${frame.chunkSeq}.", retryable = false,
                )
                return@withLock
            }
            val assembled = try {
                staged.assembler.accept(frame.chunkOffset, frame.totalBytes, frame.isLastChunk, frame.payloadBase64)
            } catch (invalid: IllegalArgumentException) {
                staged.failed = true
                staged.assembler.reset()
                slot.staged = null
                immediateOutcome = session to AcpLocalStageOutcome.Rejected(
                    frame.stageId, "invalid_chunk", redactMcpDiagnostic(invalid.message ?: "Invalid staged prompt chunk"), retryable = false,
                )
                return@withLock
            }
            staged.lastChunkSeq = frame.chunkSeq
            if (assembled != null) {
                rawComplete = assembled
                stagedStepIndex = nextIndex
                completeStage = Triple(session, staged, owner to held.session.externalSessionId)
            }
        }
        immediateOutcome?.let { (binding, outcome) ->
            pushLocalFrame(
                binding,
                EnvironmentControlFrame.AcpLocalPromptStageResult(call, frame.attachmentGeneration, outcome),
                secrets,
            )
            return
        }
        val (binding, staged, ownerAndSid) = completeStage ?: return
        val bytes = checkNotNull(rawComplete)
        val (owner, externalSessionId) = ownerAndSid
        val prefixSnapshot = mutex.withLock { owner.pendingPrefixSnapshot() }
        val validation = validateStagedPromptParts(frame.stageId, bytes, externalSessionId, prefixSnapshot, owner)
        val outcome = when (validation) {
            is StagedValidation.Rejected -> {
                mutex.withLock {
                    if (localAcquires[call.callId]?.staged === staged) {
                        staged.failed = true
                        staged.assembler.reset()
                        localAcquires[call.callId]?.staged = null
                    }
                }
                validation.outcome
            }
            is StagedValidation.Ok -> {
                mutex.withLock {
                    val slot = localAcquires[call.callId]
                    val currentOwner = localOwners[call.agentId]
                    val expectedBinding = AcpCallBinding(call, frame.attachmentGeneration, externalSessionId)
                    val held = slot?.lease
                    if (slot == null || held == null || slot.staged !== staged || currentOwner !== owner ||
                        !isBindingCurrentLocked(binding, slot, owner, held, expectedBinding) ||
                        slot.activePrompt != null || slot.authorizedStageId != null || slot.configJobs.isNotEmpty() ||
                        owner.pendingPrefixSnapshot() !== prefixSnapshot ||
                        nextWriteStepIndexOrNull(slot.admission) != stagedStepIndex
                    ) {
                        staged.assembler.reset()
                        if (slot?.staged === staged) slot.staged = null
                        AcpLocalStageOutcome.Stale(frame.stageId)
                    } else {
                        val step = AcpWriteStep(stagedStepIndex, AcpWriteKind.Prompt, validation.contentSha256)
                        staged.binding = expectedBinding
                        staged.combinedParts = validation.combinedParts
                        staged.expectedParams = validation.expectedParams
                        staged.step = step
                        staged.prefixSnapshot = prefixSnapshot
                        staged.lineBytes = validation.lineBytes
                        AcpLocalStageOutcome.Staged(frame.stageId, validation.lineBytes, step)
                    }
                }
            }
        }
        pushLocalFrame(
            binding,
            EnvironmentControlFrame.AcpLocalPromptStageResult(call, frame.attachmentGeneration, outcome),
            secrets,
        )
    }

    suspend fun handleLocalStageAbort(frame: EnvironmentControlFrame.AcpLocalPromptStageAbort) {
        mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != frame.call.generation) return
            val slot = localAcquires[frame.call.callId] ?: return
            if (slot.call != frame.call) return
            val staged = slot.staged ?: return
            if (staged.stageId == frame.stageId && staged.attachmentGeneration == frame.attachmentGeneration) {
                staged.assembler.reset()
                slot.staged = null
            }
        }
    }

    suspend fun handleLocalPromptAuthorize(frame: EnvironmentControlFrame.AcpLocalPromptAuthorize) {
        val auth = frame.authorization
        val call = auth.binding.call
        var rejectEvent: Pair<SessionBinding, AcpLocalCallEvent.NotAttempted>? = null
        val jobToStart = mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation || !session.canAccept() || !hostScope.isActive) return
            val slot = localAcquires[call.callId]
            val held = slot?.lease
            val owner = localOwners[call.agentId]
            val managed = bridges[call.bridgeId]
            if (slot == null || held == null || owner == null || managed == null || managed.owner !== owner ||
                !isBindingCurrentLocked(session, slot, owner, held, auth.binding)
            ) {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("stale", "ACP attachment is no longer active.", retryable = false)
                return@withLock null
            }
            if (slot.authorizedStageId != null) {
                if (slot.authorizedStageId == auth.stageId && slot.authorizedBinding == auth.binding && slot.authorizedStep == auth.step) {
                    return@withLock null
                }
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("conflict", "Conflicting ACP prompt authorization for active call.", retryable = false)
                return@withLock null
            }
            if (slot.configJobs.isNotEmpty()) {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("busy", "ACP config write is still active on this attachment.", retryable = false)
                return@withLock null
            }
            if (!auth.step.matchesPurpose(call.pin)) {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("purpose_mismatch", "ACP write step kind does not match call pin purpose.", retryable = false)
                return@withLock null
            }
            val expectedStepIndex = nextWriteStepIndexOrNull(slot.admission)
            if (expectedStepIndex == null || auth.step.index != expectedStepIndex) {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("out_of_order", "ACP write step ${auth.step.index} does not match expected step.", retryable = false)
                return@withLock null
            }
            val parts: JsonArray
            val expectedParams: JsonObject
            val prefixSnapshot: List<String>?
            when (auth.step.kind) {
                AcpWriteKind.Compact -> {
                    if (!owner.currentNativeCompact()) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("compact_unsupported", "ACP session does not advertise native /compact.", retryable = false)
                        return@withLock null
                    }
                    parts = AcpCompactPromptParts
                    expectedParams = acpPromptWriteParams(auth.binding.externalSessionId, parts)
                    if (acpWriteContentSha256(AcpMethodPrompt, expectedParams) != auth.step.contentSha256) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("digest_mismatch", "ACP compact authorization digest mismatch.", retryable = false)
                        return@withLock null
                    }
                    prefixSnapshot = null
                }
                AcpWriteKind.Prompt -> {
                    val staged = slot.staged
                    val combined = staged?.takeIf {
                        it.stageId == auth.stageId && it.binding == auth.binding && !it.failed
                    }?.combinedParts
                    val stagedStep = staged?.step
                    val stagedParams = staged?.expectedParams
                    if (combined == null || stagedStep == null || stagedParams == null) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("missing_stage", "ACP prompt parts were not staged before authorization.", retryable = false)
                        return@withLock null
                    }
                    if (stagedStep != auth.step) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("digest_mismatch", "ACP prompt authorization does not match frozen staged step.", retryable = false)
                        return@withLock null
                    }
                    if (owner.pendingPrefixSnapshot() !== staged.prefixSnapshot) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("prefix_changed", "ACP daemon prefix changed after staging.", retryable = false)
                        return@withLock null
                    }
                    if (owner.isAgyEmptyCatalog()) {
                        rejectEvent = session to AcpLocalCallEvent.NotAttempted("empty_agy_catalog", "AGY model catalog is empty.", retryable = false)
                        return@withLock null
                    }
                    parts = combined
                    expectedParams = stagedParams
                    prefixSnapshot = staged.prefixSnapshot
                    staged.assembler.reset()
                    slot.staged = null
                }
                AcpWriteKind.Configure -> {
                    rejectEvent = session to AcpLocalCallEvent.NotAttempted("conflict", "Configure step is not valid for prompt authorization.", retryable = false)
                    return@withLock null
                }
            }
            val bridge = owner.protocol ?: run {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("stale", "ACP protocol bridge is unavailable.", retryable = false)
                return@withLock null
            }
            val activeCall = ActiveLocalAcpCall(call, auth.binding.attachmentGeneration, auth.binding.externalSessionId)
            if (!owner.installActiveCall(activeCall)) {
                rejectEvent = session to AcpLocalCallEvent.NotAttempted("busy", "Another ACP prompt is active on this attachment.", retryable = false)
                return@withLock null
            }
            slot.authorizedStageId = auth.stageId
            slot.authorizedBinding = auth.binding
            slot.authorizedStep = auth.step
            val promptSlot = ActivePromptSlot(auth.binding, auth.stageId, auth.step, activeCall)
            slot.activePrompt = promptSlot
            hostScope.launch(start = CoroutineStart.LAZY) {
                runLocalPrompt(slot, promptSlot, owner, held, managed.local, bridge, parts, expectedParams, prefixSnapshot, auth.writeTimeoutMs)
            }.also { promptSlot.job = it }
        }
        rejectEvent?.let { (binding, event) ->
            pushSingleTerminalEvent(binding, call, auth.binding.attachmentGeneration, event, emptyList())
            return
        }
        jobToStart?.start()
    }

    private suspend fun runLocalPrompt(
        slot: LocalAcquireSlot,
        promptSlot: ActivePromptSlot,
        owner: DaemonAcpOwner,
        lease: Lease,
        transport: DaemonAcpTransport,
        bridge: AcpV1Bridge,
        parts: JsonArray,
        expectedParams: JsonObject,
        prefixSnapshot: List<String>?,
        writeTimeoutMs: Long,
    ) {
        val call = promptSlot.binding.call
        val attachmentGeneration = promptSlot.binding.attachmentGeneration
        val externalSessionId = promptSlot.binding.externalSessionId
        val activeCall = promptSlot.activeCall
        val boundedWriteTimeoutMs = writeTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        val secrets = collectAcpDiagnosticSecrets(owner.binding.args, emptyMap())
        var nextEventSeq = 0L
        var nextChunkSeq = 0L
        var sendFailed = false

        suspend fun emitEvent(event: AcpLocalCallEvent): Boolean {
            if (sendFailed) return false
            val encoded = try {
                encodeAcpLocalCallEvent(event)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                AcpHostLogger.warn {
                    "Failed encoding ACP local call event for '${call.callId.value}': ${formatMcpDiagnostic(failure, secrets)}"
                }
                sendFailed = true
                return false
            }
            val payloadToSend = if (encoded.size <= MaxAcpLocalEventBytes) {
                event to encoded
            } else if (!event.isTerminal) {
                val fallback = AcpLocalCallEvent.Interrupted(
                    "ACP event exceeded $MaxAcpLocalEventBytes byte limit.",
                    wireSendEntered = true,
                )
                fallback to encodeAcpLocalCallEvent(fallback)
            } else {
                val fallback = AcpLocalCallEvent.Interrupted(
                    "ACP terminal event exceeded $MaxAcpLocalEventBytes byte limit.",
                    wireSendEntered = true,
                )
                fallback to encodeAcpLocalCallEvent(fallback)
            }
            val chunks = encodeAcpRawChunks(payloadToSend.second, MaxAcpLocalEventBytes, AcpStreamMaxChunkBytes)
            val eventSeq = ++nextEventSeq
            for (chunk in chunks) {
                if (!promptSlot.creditWindow.awaitAndConsumePermit()) {
                    sendFailed = true
                    return false
                }
                val chunkSeq = ++nextChunkSeq
                val ok = pushLocalFrame(
                    slot.binding,
                    EnvironmentControlFrame.AcpLocalEventChunk(
                        call = call,
                        attachmentGeneration = attachmentGeneration,
                        eventSeq = eventSeq,
                        chunkSeq = chunkSeq,
                        chunkOffset = chunk.chunkOffset,
                        totalBytes = chunk.totalBytes,
                        isLastChunk = chunk.isLastChunk,
                        terminal = payloadToSend.first.isTerminal,
                        payloadBase64 = chunk.payloadBase64,
                    ),
                    secrets,
                )
                if (!ok) {
                    sendFailed = true
                    promptSlot.creditWindow.close()
                    return false
                }
            }
            if (payloadToSend.first.isTerminal) promptSlot.terminalSent = true
            return true
        }

        try {
            coroutineScope {
                val eventSender = launch {
                    var carry: AcpV1SessionUpdate? = null
                    while (true) {
                        val first = carry ?: activeCall.updates.nextOrNull() ?: break
                        carry = null
                        val firstSize = AcpLocalEventJson.encodeToString(AcpV1SessionUpdate.serializer(), first)
                            .encodeToByteArray().size
                        if (firstSize + EventBatchReserveBytes > AcpStreamMaxChunkBytes) {
                            if (!emitEvent(AcpLocalCallEvent.SessionUpdate(first))) break
                            continue
                        }
                        val batch = mutableListOf(first)
                        var batchBytes = firstSize + EventBatchReserveBytes
                        while (true) {
                            val next = activeCall.updates.pollAvailableOrNull() ?: break
                            val nextSize = AcpLocalEventJson.encodeToString(AcpV1SessionUpdate.serializer(), next)
                                .encodeToByteArray().size
                            if (batchBytes + nextSize + 4 > AcpStreamMaxChunkBytes) {
                                carry = next
                                break
                            }
                            batch.add(next)
                            batchBytes += nextSize + 4
                        }
                        val event = if (batch.size == 1) {
                            AcpLocalCallEvent.SessionUpdate(batch[0])
                        } else {
                            AcpLocalCallEvent.SessionUpdateBatch(batch)
                        }
                        if (!emitEvent(event)) break
                    }
                }
                val terminalEvent: AcpLocalCallEvent = try {
                    val remainingCredentialMs = (-owner.expiresAt.elapsedNow()).inWholeMilliseconds
                    val effectiveBudgetMs = minOf(boundedWriteTimeoutMs, remainingCredentialMs)
                    if (effectiveBudgetMs <= 0L) {
                        throw AcpWritePermitRejectedException(
                            timedOut = true,
                            message = "ACP prompt write deadline expired before wire send.",
                        )
                    }
                    val writeDeadline = TimeSource.Monotonic.markNow() + effectiveBudgetMs.milliseconds
                    val permit = DaemonAcpWritePermit(
                        generation = call.generation,
                        bridgeId = call.bridgeId,
                        binding = promptSlot.binding,
                        step = promptSlot.step,
                        expectedParams = expectedParams,
                        deadline = writeDeadline,
                        verifyAndConsume = { _ ->
                            mutex.withLock {
                                val precheckError = verifyPromptWritePreconditionsLocked(
                                    slot = slot,
                                    promptSlot = promptSlot,
                                    owner = owner,
                                    lease = lease,
                                    prefixSnapshot = prefixSnapshot,
                                )
                                if (precheckError != null) return@withLock precheckError
                                when (val taken = slot.admission.takeStep(promptSlot.binding, promptSlot.step)) {
                                    AcpCallObservation.Recorded -> {
                                        promptSlot.wireSendEntered = true
                                        if (!promptSlot.isCompact && prefixSnapshot != null) {
                                            owner.consumePrefixIfMatches(prefixSnapshot)
                                        }
                                        null
                                    }
                                    else -> "ACP single-use step consumption rejected ($taken)."
                                }
                            }
                        },
                    )
                    if (!transport.armWritePermit(permit)) {
                        throw AcpPromptNotAttemptedException("ACP transport could not arm single-use write permit.")
                    }
                    val outcome = try {
                        bridge.promptFenced(
                            externalSessionId = externalSessionId,
                            parts = parts,
                            writeTimeoutMs = effectiveBudgetMs,
                            gateLock = owner.gateLock,
                            beforeWireSend = {
                                if (writeDeadline.hasPassedNow()) {
                                    throw AcpWritePermitRejectedException(
                                        timedOut = true,
                                        message = "ACP prompt write deadline expired before wire send.",
                                    )
                                }
                                val precheckError = mutex.withLock {
                                    verifyPromptWritePreconditionsLocked(
                                        slot = slot,
                                        promptSlot = promptSlot,
                                        owner = owner,
                                        lease = lease,
                                        prefixSnapshot = prefixSnapshot,
                                    )
                                }
                                if (precheckError != null) {
                                    throw AcpPromptNotAttemptedException(precheckError)
                                }
                            },
                            onSendEntered = {
                                // Authoritative wireSendEntered and prefix consumption occur inside
                                // DaemonAcpTransport.sendLineWithTimeout only after permit + takeStep succeed.
                            },
                        ) { send, gate ->
                            synchronized(owner.gateLock) { activeCall.gate = gate }
                            send()
                            true
                        }
                    } finally {
                        transport.disarmWritePermit(permit)
                    }
                    when (outcome) {
                        AcpFencedPromptOutcome.NotSent ->
                            AcpLocalCallEvent.NotAttempted("not_sent", "ACP prompt was not sent.", retryable = false)
                        is AcpFencedPromptOutcome.Completed -> {
                            if (promptSlot.isCompact &&
                                outcome.result.stopReason == "end_turn" &&
                                outcome.cancelWritesEntered == 0 &&
                                !outcome.dirtyCancelExit
                            ) {
                                mutex.withLock { owner.rearmCompactPrefixIfNeeded() }
                            }
                            AcpLocalCallEvent.Completed(
                                result = outcome.result,
                                cancelWritesEntered = outcome.cancelWritesEntered,
                                dirtyCancelExit = outcome.dirtyCancelExit,
                            )
                        }
                    }
                } catch (notAttempted: AcpPromptNotAttemptedException) {
                    AcpLocalCallEvent.NotAttempted(
                        stage = if (notAttempted is AcpWritePermitRejectedException && notAttempted.timedOut) {
                            "write_timeout"
                        } else {
                            "before_wire_send"
                        },
                        message = redactMcpDiagnostic(notAttempted.message.orEmpty()),
                        retryable = false,
                    )
                } catch (attach: AcpAttachFailure) {
                    if (!promptSlot.wireSendEntered) {
                        AcpLocalCallEvent.NotAttempted(attach.stage, redactMcpDiagnostic(attach.message.orEmpty()), attach.retryable)
                    } else {
                        AcpLocalCallEvent.Failed(
                            stage = attach.stage,
                            message = redactMcpDiagnostic(attach.message.orEmpty()),
                            retryable = attach.retryable,
                            wireSendEntered = true,
                        )
                    }
                } catch (rpc: AcpRpcException) {
                    val cancelWrites = synchronized(owner.gateLock) { activeCall.gate?.cancelWritesEnteredSnapshot() ?: 0 }
                    AcpLocalCallEvent.Failed(
                        stage = "prompt",
                        message = redactMcpDiagnostic(rpc.message.orEmpty()),
                        rpcCode = rpc.code,
                        rpcMessage = rpc.rpcMessage,
                        rpcDataJson = rpc.data?.toString(),
                        retryable = false,
                        cancelWritesEntered = cancelWrites,
                        dirtyCancelExit = cancelWrites > 0,
                        wireSendEntered = promptSlot.wireSendEntered,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    AcpLocalCallEvent.Interrupted(
                        message = formatMcpDiagnostic(failure, secrets),
                        wireSendEntered = promptSlot.wireSendEntered,
                    )
                } finally {
                    activeCall.updates.finish()
                }
                eventSender.join()
                val pendingCancelAcks = synchronized(owner.gateLock) { promptSlot.inFlightCancelAcks.toList() }
                if (pendingCancelAcks.isNotEmpty()) {
                    withTimeoutOrNull(MaxAcpLocalCancelWriteMillis + 500L) {
                        pendingCancelAcks.forEach { it.await() }
                    }
                }
                if (!sendFailed) {
                    emitEvent(terminalEvent)
                }
            }
        } finally {
            withContext(NonCancellable) {
                owner.clearActiveCall(activeCall)
                activeCall.updates.abortAndClear()
                promptSlot.creditWindow.close()
                val retire = mutex.withLock {
                    if (slot.activePrompt === promptSlot) slot.activePrompt = null
                    val needsRetire = promptSlot.wireSendEntered && !promptSlot.terminalSent
                    if (needsRetire) {
                        owner.retireOnRelease = true
                        retireLocal(owner)
                    }
                    needsRetire
                }
                if (retire) {
                    AcpHostLogger.debug { "Retired local ACP attachment after incomplete prompt for call '${call.callId.value}'." }
                }
            }
        }
    }

    suspend fun handleLocalPromptCancel(frame: EnvironmentControlFrame.AcpLocalPromptCancel) {
        val call = frame.binding.call
        var ackStatus: AcpLocalCancelStatus? = null
        var sessionToReply: SessionBinding? = null
        var target: Triple<SessionBinding, DaemonAcpTransport, AcpV1Bridge.PromptRpcGate>? = null
        var activeCallRef: ActiveLocalAcpCall? = null
        var ownerRef: DaemonAcpOwner? = null
        var promptRef: ActivePromptSlot? = null
        var cancelAckDone: CompletableDeferred<Unit>? = null
        mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation || !session.canAccept()) return
            sessionToReply = session
            val slot = localAcquires[call.callId]
            val prompt = slot?.activePrompt
            val owner = localOwners[call.agentId]
                val localTransport = owner?.let { bridges[it.binding.bridgeId]?.local }
            if (slot == null || slot.call != call || slot.released || prompt == null || owner == null ||
                localTransport == null || prompt.binding != frame.binding || !isCurrent(owner)
            ) {
                ackStatus = AcpLocalCancelStatus.Stale
                return@withLock
            }
            val activeCall = prompt.activeCall
            val decided = synchronized(owner.gateLock) {
                val existing = activeCall.cancelStatuses[frame.cancelSeq]
                if (existing != null) {
                    AcpLocalCancelStatus.IgnoredDuplicate
                } else if (frame.cancelSeq >= 2 && !frame.cancelUnfencedConfirmed) {
                    AcpLocalCancelStatus.RejectedNeedsFence
                } else {
                    val gate = activeCall.gate
                    when {
                        gate == null || !gate.isPromptSendCompleted() -> AcpLocalCancelStatus.IgnoredNotReady
                        gate.isSealed() -> AcpLocalCancelStatus.IgnoredSealed
                        else -> {
                            val entered = gate.tryEnterCancelWrite {
                                !owner.retiring && owner.protocol?.isOpen == true
                            }
                            if (entered == null) {
                                AcpLocalCancelStatus.IgnoredSealed
                            } else {
                                activeCall.cancelStatuses[frame.cancelSeq] = AcpLocalCancelStatus.Entered
                                cancelAckDone = CompletableDeferred<Unit>().also { prompt.inFlightCancelAcks.add(it) }
                                null
                            }
                        }
                    }
                }
            }
            if (decided != null) {
                ackStatus = decided
            } else {
                activeCallRef = activeCall
                ownerRef = owner
                promptRef = prompt
                target = Triple(session, localTransport, checkNotNull(activeCall.gate))
            }
        }
        val replyBinding = sessionToReply ?: return
        val status = ackStatus
        if (status != null) {
            pushLocalFrame(
                replyBinding,
                EnvironmentControlFrame.AcpLocalPromptCancelAck(call, frame.binding.attachmentGeneration, frame.cancelSeq, status),
                emptyList(),
            )
            return
        }
        val (binding, transport, gate) = target ?: return
        val activeCall = checkNotNull(activeCallRef)
        val owner = checkNotNull(ownerRef)
        val prompt = checkNotNull(promptRef)
        val ackDone = checkNotNull(cancelAckDone)
        val cancelJob = hostScope.launch {
            var succeeded = false
            try {
                transport.sendCancelLine(frame.binding.externalSessionId, MaxAcpLocalCancelWriteMillis)
                succeeded = true
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
            } catch (failure: Exception) {
                gate.tryFailOrTimeout(
                    IllegalStateException("ACP cancel #${frame.cancelSeq} write failed: ${redactMcpDiagnostic(failure.message.orEmpty())}", failure),
                )
            } finally {
                try {
                    gate.finishCancelWrite(succeeded)
                    if (!succeeded) {
                        synchronized(owner.gateLock) { activeCall.cancelStatuses[frame.cancelSeq] = AcpLocalCancelStatus.Entered }
                    }
                    pushLocalFrame(
                        binding,
                        EnvironmentControlFrame.AcpLocalPromptCancelAck(
                            call, frame.binding.attachmentGeneration, frame.cancelSeq, AcpLocalCancelStatus.Entered,
                        ),
                        emptyList(),
                    )
                } finally {
                    synchronized(owner.gateLock) { prompt.inFlightCancelAcks.remove(ackDone) }
                    ackDone.complete(Unit)
                }
            }
        }
        cancelJob.invokeOnCompletion {
            synchronized(owner.gateLock) { prompt.inFlightCancelAcks.remove(ackDone) }
            ackDone.complete(Unit)
        }
    }

    suspend fun handleLocalConfigWrite(frame: EnvironmentControlFrame.AcpLocalConfigWrite) {
        val call = frame.binding.call
        val expectedParams = acpConfigWriteParams(frame.binding.externalSessionId, frame.configId, frame.value)
        val expectedDigest = acpWriteContentSha256(AcpMethodSetConfigOption, expectedParams)
        val boundedTimeoutMs = frame.timeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        val opDeadline = TimeSource.Monotonic.markNow() + boundedTimeoutMs.milliseconds
        var immediate: Pair<SessionBinding, AcpLocalConfigOutcome>? = null
        val jobToStart = mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != call.generation || !session.canAccept() || !hostScope.isActive) return
            val slot = localAcquires[call.callId]
            val held = slot?.lease
            val owner = localOwners[call.agentId]
            val bridge = owner?.protocol
            val managed = bridges[call.bridgeId]
            if (slot == null || held == null || owner == null || bridge == null ||
                managed == null || managed.owner !== owner ||
                !isBindingCurrentLocked(session, slot, owner, held, frame.binding) ||
                slot.activePrompt != null || slot.authorizedStageId != null
            ) {
                immediate = session to AcpLocalConfigOutcome.Stale
                return@withLock null
            }
            slot.settledConfigOps[frame.opId]?.let { cached ->
                immediate = session to if (cached.matches(frame)) cached.outcome else {
                    AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for opId.", retryable = false)
                }
                return@withLock null
            }
            slot.configJobs[frame.opId]?.let { active ->
                if (!active.matches(frame)) {
                    immediate = session to AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for active opId.", retryable = false)
                }
                return@withLock null
            }
            if (slot.configJobs.isNotEmpty()) {
                immediate = session to AcpLocalConfigOutcome.Rejected("busy", "Another ACP config write is active on this attachment.", retryable = false)
                return@withLock null
            }
            if (frame.step.kind != AcpWriteKind.Configure || !frame.step.matchesPurpose(call.pin) ||
                frame.step.contentSha256 != expectedDigest
            ) {
                immediate = session to AcpLocalConfigOutcome.Rejected("digest_mismatch", "ACP config write step digest or purpose mismatch.", retryable = false)
                return@withLock null
            }
            slot.settledConfigByStep[frame.step]?.let { cached ->
                immediate = session to if (cached.matches(frame)) cached.outcome else {
                    AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for step.", retryable = false)
                }
                return@withLock null
            }
            val lastTaken = slot.admission.lastTaken
            if (lastTaken != null && frame.step.index == lastTaken.index) {
                immediate = session to if (lastTaken == frame.step) AcpLocalConfigOutcome.Stale else {
                    AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for consumed step.", retryable = false)
                }
                return@withLock null
            }
            val expectedNextIndex = nextWriteStepIndexOrNull(slot.admission)
            if (expectedNextIndex == null || frame.step.index < expectedNextIndex) {
                immediate = session to AcpLocalConfigOutcome.Stale
                return@withLock null
            }
            if (frame.step.index != expectedNextIndex) {
                immediate = session to AcpLocalConfigOutcome.Rejected("out_of_order", "ACP config write step ${frame.step.index} does not match expected step $expectedNextIndex.", retryable = false)
                return@withLock null
            }
            val job = hostScope.launch(start = CoroutineStart.LAZY) {
                runLocalConfigWrite(session, slot, owner, held, managed.local, bridge, frame, expectedParams, opDeadline)
            }
            slot.configJobs[frame.opId] = ActiveConfigJob(frame.binding, frame.configId, frame.value, frame.step, job)
            job
        }
        immediate?.let { (binding, outcome) ->
            pushLocalFrame(
                binding,
                EnvironmentControlFrame.AcpLocalConfigWriteResult(call, frame.binding.attachmentGeneration, frame.opId, outcome),
                emptyList(),
            )
            return
        }
        jobToStart?.start()
    }

    private suspend fun runLocalConfigWrite(
        binding: SessionBinding,
        slot: LocalAcquireSlot,
        owner: DaemonAcpOwner,
        held: Lease,
        transport: DaemonAcpTransport,
        bridge: AcpV1Bridge,
        frame: EnvironmentControlFrame.AcpLocalConfigWrite,
        expectedParams: JsonObject,
        opDeadline: TimeSource.Monotonic.ValueTimeMark,
    ) {
        val call = frame.binding.call
        val self = currentCoroutineContext()[Job]
        var stepConsumed = false
        try {
            val outcome = try {
            owner.configMutex.withLock {
                val preOutcome = mutex.withLock {
                    slot.settledConfigByStep[frame.step]?.let { cached ->
                        return@withLock if (cached.matches(frame)) cached.outcome else {
                            AcpLocalConfigOutcome.Rejected("conflict", "Conflicting ACP config write for step.", retryable = false)
                        }
                    }
                    if (!isBindingCurrentLocked(binding, slot, owner, held, frame.binding) ||
                        slot.activePrompt != null || slot.authorizedStageId != null ||
                        nextWriteStepIndexOrNull(slot.admission) != frame.step.index
                    ) {
                        return@withLock AcpLocalConfigOutcome.Stale
                    }
                    // A Configure step advances the step index; drop any pre-staged prompt bound to the old index.
                    slot.staged?.assembler?.reset()
                    slot.staged = null
                    null
                }
                if (preOutcome != null) return@withLock preOutcome
                val remainingMs = minOf(
                    (-opDeadline.elapsedNow()).inWholeMilliseconds,
                    (-owner.expiresAt.elapsedNow()).inWholeMilliseconds,
                )
                if (remainingMs <= 0L) {
                    return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write deadline expired before wire send.", retryable = false)
                }
                val effectiveTimeoutMs = remainingMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
                val effectiveDeadline = TimeSource.Monotonic.markNow() + effectiveTimeoutMs.milliseconds
                val permit = DaemonAcpWritePermit(
                    generation = call.generation,
                    bridgeId = call.bridgeId,
                    binding = frame.binding,
                    step = frame.step,
                    expectedParams = expectedParams,
                    deadline = effectiveDeadline,
                    verifyAndConsume = { _ ->
                        mutex.withLock {
                            if (!isBindingCurrentLocked(binding, slot, owner, held, frame.binding) ||
                                slot.activePrompt != null || slot.authorizedStageId != null
                            ) {
                                return@withLock "ACP attachment or lease invalid before config write."
                            }
                            when (val taken = slot.admission.takeStep(frame.binding, frame.step)) {
                                AcpCallObservation.Recorded -> {
                                    stepConsumed = true
                                    null
                                }
                                else -> "ACP config single-use step consumption rejected ($taken)."
                            }
                        }
                    },
                )
                if (!transport.armWritePermit(permit)) {
                    return@withLock AcpLocalConfigOutcome.Stale
                }
                try {
                    val detailed = withTimeoutOrNull(effectiveTimeoutMs) {
                        bridge.setConfigOptionDetailed(frame.binding.externalSessionId, frame.configId, frame.value)
                    } ?: return@withLock AcpLocalConfigOutcome.Rejected("timeout", "ACP config write timed out.", retryable = false)
                    AcpLocalConfigOutcome.Succeeded(
                        options = detailed.options,
                        freshObservedValue = detailed.freshObservedValue,
                        configRev = owner.latestConfigRev(),
                    )
                } finally {
                    transport.disarmWritePermit(permit)
                }
            }
            } catch (rejected: AcpWritePermitRejectedException) {
                if (rejected.timedOut) {
                    AcpLocalConfigOutcome.Rejected("timeout", redactMcpDiagnostic(rejected.message.orEmpty()), retryable = false)
                } else {
                    AcpLocalConfigOutcome.Stale
                }
            } catch (rpc: AcpRpcException) {
                // Ordinary RPC rejection must not tear down a healthy bridge.
                AcpLocalConfigOutcome.Rejected(
                    stage = "set_config_option",
                    message = redactMcpDiagnostic(rpc.message.orEmpty()),
                    rpcCode = rpc.code,
                    retryable = false,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AcpLocalConfigOutcome.Disconnected
            }
            val shouldSend = mutex.withLock {
                if (slot.configJobs[frame.opId]?.job === self) slot.configJobs.remove(frame.opId)
                if (stepConsumed) {
                    val settled = SettledConfigWrite(frame.binding, frame.configId, frame.value, frame.step, outcome)
                    putBounded(slot.settledConfigOps, frame.opId, settled, MaxRetainedLocalConfigResults)
                    putBounded(slot.settledConfigByStep, frame.step, settled, MaxRetainedLocalConfigResults)
                }
                activeSession === binding && binding.canAccept()
            }
            if (shouldSend) {
                pushLocalFrame(
                    binding,
                    EnvironmentControlFrame.AcpLocalConfigWriteResult(call, frame.binding.attachmentGeneration, frame.opId, outcome),
                    emptyList(),
                )
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (slot.configJobs[frame.opId]?.job === self) slot.configJobs.remove(frame.opId)
                }
            }
        }
    }

    suspend fun handleLocalEventAck(frame: EnvironmentControlFrame.AcpLocalEventAck) {
        val window = mutex.withLock {
            val session = activeSession ?: return
            if (session.generation != frame.call.generation) return
            val slot = localAcquires[frame.call.callId] ?: return
            if (slot.call != frame.call) return
            slot.activePrompt?.takeIf { it.binding.attachmentGeneration == frame.attachmentGeneration }?.creditWindow
        } ?: return
        window.recordAck(frame.ackedChunks)
    }

    private sealed interface StagedValidation {
        data class Ok(
            val combinedParts: JsonArray,
            val expectedParams: JsonObject,
            val contentSha256: String,
            val lineBytes: Int,
        ) : StagedValidation
        data class Rejected(val outcome: AcpLocalStageOutcome.Rejected) : StagedValidation
    }

    private fun validateStagedPromptParts(
        stageId: String,
        rawBytes: ByteArray,
        externalSessionId: String,
        prefixSnapshot: List<String>,
        owner: DaemonAcpOwner,
    ): StagedValidation {
        val parsed = try {
            AcpContractJson.parseToJsonElement(rawBytes.decodeToString()) as? JsonArray
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return StagedValidation.Rejected(
            AcpLocalStageOutcome.Rejected(stageId, "invalid_parts", "ACP prompt parts must be a JSON array.", retryable = false),
        )
        for (elem in parsed) {
            val obj = elem as? JsonObject ?: return StagedValidation.Rejected(
                AcpLocalStageOutcome.Rejected(stageId, "invalid_parts", "ACP prompt part must be a JSON object.", retryable = false),
            )
            val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val valid = when (type) {
                "text" -> (obj["text"] as? JsonPrimitive)?.isString == true
                "image" -> (obj["data"] as? JsonPrimitive)?.isString == true &&
                    (obj["mimeType"] as? JsonPrimitive)?.isString == true
                else -> false
            }
            if (!valid) {
                return StagedValidation.Rejected(
                    AcpLocalStageOutcome.Rejected(stageId, "invalid_parts", "Unsupported or malformed ACP prompt part.", retryable = false),
                )
            }
        }
        if (owner.isAgyEmptyCatalog()) {
            return StagedValidation.Rejected(
                AcpLocalStageOutcome.Rejected(stageId, "empty_agy_catalog", "AGY model catalog is empty.", retryable = false),
            )
        }
        val combined = if (prefixSnapshot.isEmpty()) {
            parsed
        } else {
            buildJsonArray {
                for (prefix in prefixSnapshot) {
                    add(buildJsonObject { put("type", "text"); put("text", prefix) })
                }
                for (elem in parsed) add(elem)
            }
        }
        val expectedParams = acpPromptWriteParams(externalSessionId, combined)
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", WorstCasePromptRpcId)
            put("method", AcpMethodPrompt)
            put("params", expectedParams)
        }
        val lineBytes = AcpContractJson.encodeToString(JsonObject.serializer(), request).encodeToByteArray().size
        if (lineBytes > AcpStreamMaxLineBytes) {
            return StagedValidation.Rejected(
                AcpLocalStageOutcome.Rejected(
                    stageId,
                    "line_too_long",
                    "ACP session/prompt line ($lineBytes bytes) exceeds 32 MiB limit.",
                    retryable = false,
                ),
            )
        }
        val contentSha256 = acpWriteContentSha256(AcpMethodPrompt, expectedParams)
        return StagedValidation.Ok(combined, expectedParams, contentSha256, lineBytes)
    }

    private fun buildLocalAcquirePreparation(frame: EnvironmentControlFrame.AcpLocalAcquire): LocalAcquirePreparation =
        when (val mode = frame.mode) {
            is AcpLocalAcquireMode.Reuse -> LocalAcquirePreparation(
                command = frame.target.command,
                args = frame.target.args.toList(),
                systemPromptAppend = frame.target.systemPromptAppend,
                isReuse = true,
                externalSessionId = mode.externalSessionId,
                reuseAttachmentGeneration = mode.attachmentGeneration,
                newSessionHistorySha256 = null,
            )
            is AcpLocalAcquireMode.Open -> LocalAcquirePreparation(
                command = frame.target.command,
                args = frame.target.args.toList(),
                systemPromptAppend = frame.target.systemPromptAppend,
                isReuse = false,
                externalSessionId = mode.externalSessionId,
                reuseAttachmentGeneration = null,
                newSessionHistorySha256 = mode.newSessionHistory?.let {
                    SHA256().digest(it.encodeToByteArray()).toHexString()
                },
            )
        }

    private fun nextWriteStepIndexOrNull(admission: AcpPromptAdmission<LocalAcquirePreparation>): Long? {
        if (admission.isSealed || admission.binding == null) return null
        val previous = admission.lastTaken ?: return 0L
        if (previous.kind != AcpWriteKind.Configure || previous.index == Long.MAX_VALUE) return null
        return previous.index + 1L
    }

    private fun isBindingCurrentLocked(
        session: SessionBinding,
        slot: LocalAcquireSlot,
        owner: DaemonAcpOwner,
        held: Lease,
        expected: AcpCallBinding,
    ): Boolean =
        activeSession === session && session.canAccept() &&
            !slot.released && slot.call == expected.call && slot.lease === held && owner.lease === held &&
            isCurrent(owner) && owner.matchesIdentity(expected.call) &&
            owner.matchesAttachment(expected.attachmentGeneration) &&
            held.attachmentGeneration == expected.attachmentGeneration &&
            held.session.externalSessionId == expected.externalSessionId &&
            slot.admission.binding == expected && !slot.admission.isSealed

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, limit: Int) {
        while (map.size >= limit) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = value
    }

    private fun verifyPromptWritePreconditionsLocked(
        slot: LocalAcquireSlot,
        promptSlot: ActivePromptSlot,
        owner: DaemonAcpOwner,
        lease: Lease,
        prefixSnapshot: List<String>?,
    ): String? {
        if (!isBindingCurrentLocked(slot.binding, slot, owner, lease, promptSlot.binding) ||
            slot.authorizedBinding != promptSlot.binding || slot.authorizedStep != promptSlot.step ||
            slot.activePrompt !== promptSlot || slot.configJobs.isNotEmpty()
        ) {
            return "ACP attachment or lease invalid before wire send."
        }
        if (!promptSlot.step.matchesPurpose(promptSlot.binding.call.pin)) {
            return "ACP write step purpose mismatch before wire send."
        }
        if (promptSlot.isCompact) {
            if (!owner.currentNativeCompact()) {
                return "ACP session no longer advertises native /compact."
            }
        } else {
            if (owner.isAgyEmptyCatalog()) {
                return "AGY model catalog invalid before wire send."
            }
            if (prefixSnapshot == null || owner.pendingPrefixSnapshot() !== prefixSnapshot) {
                return "ACP daemon prefix changed before wire send."
            }
        }
        return null
    }

    private suspend fun pushSingleTerminalEvent(
        binding: SessionBinding,
        call: AcpCallIdentity,
        attachmentGeneration: Long,
        event: AcpLocalCallEvent,
        secrets: List<String>,
    ) {
        val bytes = encodeAcpLocalCallEvent(event)
        val chunks = encodeAcpRawChunks(bytes, MaxAcpLocalEventBytes, AcpStreamMaxChunkBytes)
        var seq = 0L
        for (chunk in chunks) {
            val ok = pushLocalFrame(
                binding,
                EnvironmentControlFrame.AcpLocalEventChunk(
                    call = call,
                    attachmentGeneration = attachmentGeneration,
                    eventSeq = 1L,
                    chunkSeq = ++seq,
                    chunkOffset = chunk.chunkOffset,
                    totalBytes = chunk.totalBytes,
                    isLastChunk = chunk.isLastChunk,
                    terminal = event.isTerminal,
                    payloadBase64 = chunk.payloadBase64,
                ),
                secrets,
            )
            if (!ok) return
        }
    }

    private fun retireLocalOwnerLocked(call: AcpCallIdentity, attachmentGeneration: Long?) {
        val owner = localOwners[call.agentId] ?: return
        if (!owner.matchesIdentity(call) || owner.retiring) return
        if (attachmentGeneration != null && !owner.matchesAttachment(attachmentGeneration)) return
        if (owner.idle != null) retireLocal(owner) else owner.retireOnRelease = true
    }

    private fun pruneSettledLocalAcquiresLocked() {
        if (localAcquires.size < MaxRetainedLocalAcquireResults) return
        val iterator = localAcquires.entries.iterator()
        while (iterator.hasNext() && localAcquires.size >= MaxRetainedLocalAcquireResults) {
            val slot = iterator.next().value
            if (slot.lease == null && slot.job?.isActive != true && slot.activePrompt == null && slot.configJobs.isEmpty()) {
                slot.staged?.assembler?.reset()
                slot.staged = null
                iterator.remove()
            }
        }
    }

    private suspend fun pushLocalAcquireResult(
        binding: SessionBinding,
        frame: EnvironmentControlFrame.AcpLocalAcquireResult,
        secrets: List<String>,
    ): Boolean = pushLocalFrame(binding, frame, secrets)

    private suspend fun pushLocalFrame(
        binding: SessionBinding,
        frame: EnvironmentControlFrame,
        secrets: List<String>,
    ): Boolean = try {
        withTimeoutOrNull(30.seconds) {
            binding.sendControl(frame)
            true
        } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AcpHostLogger.warn {
            "Failed sending ACP local frame ${frame::class.simpleName}: ${formatMcpDiagnostic(failure, secrets)}"
        }
        false
    }

    suspend fun releaseLocal(lease: Lease) = withContext(NonCancellable) {
        val timer = mutex.withLock {
            val owner = localOwners[lease.binding.host.agentId] ?: return@withLock null
            if (owner.lease !== lease) return@withLock null
            owner.lease = null
            if (owner.retireOnRelease || !isCurrent(owner)) {
                retireLocal(owner)
                return@withLock null
            }
            hostScope.launch(start = CoroutineStart.LAZY) {
                delay(minOf(5.minutes, -owner.expiresAt.elapsedNow()))
                val self = currentCoroutineContext()[Job]
                mutex.withLock {
                    if (owner.idle === self && owner.lease == null) {
                        owner.idle = null
                        retireLocal(owner)
                    }
                }
            }.also { owner.idle = it }
        }
        timer?.start()
        Unit
    }

    private fun isCurrent(owner: DaemonAcpOwner): Boolean {
        val target = owner.binding
        val session = activeSession ?: return false
        val managed = bridges[target.bridgeId] ?: return false
        return session.generation == target.host.connectionGeneration && managed.generation == session.generation &&
            session.canAccept() && managed.lifecycle.isActive &&
            localOwners[target.host.agentId] === owner && managed.owner === owner && !owner.retiring &&
            !owner.expiresAt.hasPassedNow() && !managed.stopSignal.isCompleted && !managed.session.exitCode.isCompleted &&
            owner.protocol?.isOpen == true
    }

    private fun retireLocal(owner: DaemonAcpOwner) {
        if (localOwners[owner.binding.host.agentId] !== owner || owner.retiring) return
        owner.retire()
        val id = owner.binding.bridgeId
        opening.remove(id)?.cancel()
        if (!owner.ready.isCompleted) lifecycles[id]?.cancel()
        bridges[id]?.takeIf { it.owner === owner }?.local?.clearAllWritePermits()
        bridges[id]?.takeIf { it.owner === owner }?.stopSignal?.complete(
            BridgeStopSignal.ProtocolFailure("Local ACP attachment retired"),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runOpeningBridge(
        frame: LocalLaunchSpec,
        binding: SessionBinding,
        slotJob: Job,
        owner: DaemonAcpOwner,
    ) {
        val secrets = collectAcpDiagnosticSecrets(frame.args, frame.environment)
        val executable = redactMcpDiagnostic(frame.command, secrets)
        var processSession: ProcessSession? = null
        var acceptedBridge: ManagedBridge? = null
        var localBridge: AcpV1Bridge? = null
        var deferredProtocolFailure: AcpBridgeState.Exited? = null
        var exitObservationFailure: Throwable? = null
        var reportObservationFailure: Throwable? = null
        var primaryFailure: Throwable? = null
        var cleanupFailure: Throwable? = null
        fun recordCleanup(next: Throwable) {
            val first = cleanupFailure
            when {
                first == null -> cleanupFailure = next
                first is Exception && next is Error -> {
                    next.suppressOnce(first)
                    cleanupFailure = next
                }
                else -> first.suppressOnce(next)
            }
        }
        try {
            val stillValidBeforeStart = mutex.withLock {
                if (opening[frame.bridgeId] !== slotJob) {
                    false
                } else if (activeSession !== binding || !binding.canAccept() ||
                    owner.retiring || owner.expiresAt.hasPassedNow()
                ) {
                    opening.remove(frame.bridgeId)
                    false
                } else {
                    true
                }
            }
            if (!stillValidBeforeStart) return
            currentCoroutineContext().ensureActive()

            processSession = try {
                // Do not pass the daemon's own connection token or a stale Agent CLI target.
                val environment = frame.environment + ("KODEX_AGENT_TOKEN" to "")
                val scopedEnvironment = if ("KODEX_ACP_SESSION_ID" in frame.environment) {
                    environment + ("KODEX_AGENT_ID" to "")
                } else environment
                processClient.start(
                    ProcessCommand(executable = frame.command, arguments = frame.args, environment = scopedEnvironment),
                )
            } catch (failure: Throwable) {
                if (failure.hasUnconfirmedAcpRollback()) {
                    withContext(NonCancellable) {
                        mutex.withLock { unconfirmed[frame.bridgeId] = null }
                    }
                }
                if (failure is CancellationException || failure !is Exception) throw failure
                val message = "Failed to start ACP client '$executable': ${formatMcpDiagnostic(failure, secrets)}"
                AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
                val shouldReport = mutex.withLock {
                    takeOpening(frame.bridgeId, slotJob) && activeSession === binding && binding.canAccept()
                }
                if (shouldReport) {
                    pushState(binding, frame.bridgeId, AcpBridgeState.Exited(message = message), secrets)
                }
                return
            }

            val managed = ManagedBridge(
                generation = binding.generation,
                bridgeId = frame.bridgeId,
                session = processSession,
                lifecycle = slotJob,
                secrets = secrets,
                stdinQueue = BoundedStdinQueue(maxStdinQueuedFrames, maxStdinQueuedBytes),
                owner = owner,
            )
            val accepted = mutex.withLock {
                if (!takeOpening(frame.bridgeId, slotJob) || activeSession !== binding || !binding.canAccept() ||
                    owner.retiring || owner.expiresAt.hasPassedNow()
                ) {
                    return@withLock false
                }
                bridges[frame.bridgeId] = managed
                acceptedBridge = managed
                true
            }
            if (!accepted) return
            coroutineScope {
                try {
                    val stderr = async { drainStderr(managed) }
                    @OptIn(NativeProcessAdapterApi::class)
                    val managedHandle = processSession as? NativeManagedProcessHandle
                    @OptIn(NativeProcessAdapterApi::class)
                    managedHandle?.let { handle ->
                        launch {
                            val decided = handle.abnormalDecision.await()
                            if (decided.kind == NativeProcessTeardownKind.TimedOut || decided.reason != null) {
                                val reason = decided.reason?.let {
                                    "ACP process terminated: ${formatMcpDiagnostic(it, secrets)}"
                                } ?: "ACP process timed out waiting after exit"
                                managed.stdinQueue.abortAndClear()
                                managed.stopSignal.complete(BridgeStopSignal.ProtocolFailure(reason))
                            } else {
                                managed.stopSignal.complete(BridgeStopSignal.SessionDetached)
                            }
                        }
                    }
                    val bridge = managed.local.start(this, owner)
                    localBridge = bridge
                    mutex.withLock {
                        if (activeSession !== binding || owner.retiring) return@coroutineScope
                        owner.protocol = bridge
                        if (!isCurrent(owner)) return@coroutineScope
                    }
                    val stdout = async { pumpStdout(managed) }
                    val stdinWriter = launch { pumpStdin(managed) }
                    val exitObserver = async {
                        try {
                            ProcessExitObservation(code = processSession.exitCode.await(), failure = null)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            ProcessExitObservation(code = null, failure = failure)
                        }
                    }

                    owner.ready.complete(Unit)
                    val outcome = select<BridgeRunOutcome> {
                        managed.stopSignal.onAwait { BridgeRunOutcome.Stopped(it) }
                        exitObserver.onAwait { BridgeRunOutcome.ProcessExited(it) }
                    }

                    when (outcome) {
                        is BridgeRunOutcome.ProcessExited -> {
                            mutex.withLock { owner.retire() }
                            val rawExitCode = outcome.observation.code
                            val obsFailure = outcome.observation.failure
                            if (obsFailure != null) {
                                managed.stdinQueue.abortAndClear()
                                exitObservationFailure = obsFailure
                            } else {
                                managed.stdinQueue.abortAndClear()
                                stdinWriter.cancel()
                                val stdoutDrain = withTimeoutOrNull(postExitPipeDrainTimeoutMillis) {
                                    drainStdoutAfterExit(managed, stdout)
                                } ?: StdoutDrainOutcome.TimedOutInPipeRead
                                if (stdoutDrain !is StdoutDrainOutcome.Completed) {
                                    stdout.cancelAndJoin()
                                }
                                val stderrDrain = when (stdoutDrain) {
                                    is StdoutDrainOutcome.Stopped -> {
                                        stderr.cancelAndJoin()
                                        null
                                    }
                                    else -> drainStderrAfterExit(managed, stderr).also {
                                        if (it !is StderrDrainOutcome.Completed) stderr.cancelAndJoin()
                                    }
                                }
                                when (val winningSignal = claimNaturalExitOrAwaitStop(managed, binding)) {
                                    BridgeStopSignal.RemoteClose,
                                    BridgeStopSignal.SessionDetached,
                                    -> Unit
                                    is BridgeStopSignal.ProtocolFailure -> {
                                        AcpHostLogger.warn { "Bridge '${frame.bridgeId}' terminated: ${winningSignal.reason}" }
                                        deferredProtocolFailure = AcpBridgeState.Exited(
                                            exitCode = rawExitCode?.takeUnless { it == 0 },
                                            message = winningSignal.reason,
                                        )
                                    }
                                    null -> {
                                        val stdoutResult = (stdoutDrain as? StdoutDrainOutcome.Completed)?.result
                                        val stdoutCleanlyDrained = stdoutResult?.cleanEof == true
                                        val reportedExitCode = if (!stdoutCleanlyDrained && rawExitCode == 0) null else rawExitCode
                                        val message = buildString {
                                            append("ACP client '$executable' exited")
                                            if (rawExitCode != null) append(" with code $rawExitCode")
                                            if (!stdoutCleanlyDrained && rawExitCode == 0) {
                                                append(" (suppressing clean exitCode=0 because stdout did not reach EOF)")
                                            }
                                            when (stderrDrain) {
                                                StderrDrainOutcome.TimedOut -> append("\nTimed out draining ACP stderr pipe after exit")
                                                is StderrDrainOutcome.Completed -> stderrDrain.error?.let { append("\n").append(it) }
                                                is StderrDrainOutcome.Stopped, null -> Unit
                                            }
                                            managed.stderrTail.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
                                        }
                                        AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
                                        deferredProtocolFailure = AcpBridgeState.Exited(reportedExitCode, message)
                                    }
                                }
                            }
                        }

                        is BridgeRunOutcome.Stopped -> {
                            when (val signal = outcome.signal) {
                                BridgeStopSignal.RemoteClose,
                                BridgeStopSignal.SessionDetached,
                                -> Unit
                                is BridgeStopSignal.ProtocolFailure -> {
                                    AcpHostLogger.warn { "Bridge '${frame.bridgeId}' terminated: ${signal.reason}" }
                                    deferredProtocolFailure = AcpBridgeState.Exited(exitCode = null, message = signal.reason)
                                }
                            }
                        }
                    }
                } finally {
                    // Cancel only this bridge's pumps/observer and immediately request process
                    // termination without suspending so teardown never stalls on a blocked stdin write.
                    this@coroutineScope.coroutineContext.cancelChildren()
                    try {
                        processSession.close()
                    } catch (failure: Throwable) {
                        recordCleanup(failure)
                    }
                    localBridge?.close()
                }
            }
            val failedObservation = exitObservationFailure
            if (failedObservation != null) {
                when (val winningSignal = claimNaturalExitOrAwaitStop(managed, binding)) {
                    null -> reportObservationFailure = failedObservation
                    is BridgeStopSignal.ProtocolFailure -> {
                        AcpHostLogger.warn { "Bridge '${frame.bridgeId}' terminated: ${winningSignal.reason}" }
                        deferredProtocolFailure = AcpBridgeState.Exited(exitCode = null, message = winningSignal.reason)
                    }
                    BridgeStopSignal.RemoteClose,
                    BridgeStopSignal.SessionDetached,
                    -> Unit
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { owner.retire() }
                owner.ready.complete(Unit)
                try {
                    acceptedBridge?.stdinQueue?.abortAndClear()
                } catch (failure: Throwable) {
                    recordCleanup(failure)
                }
                try {
                    processSession?.closeAndJoin()
                } catch (failure: Throwable) {
                    processSession?.exitCode?.let { exit -> mutex.withLock { unconfirmed[frame.bridgeId] = exit } }
                    recordCleanup(failure)
                } finally {
                    mutex.withLock {
                        takeOpening(frame.bridgeId, slotJob)
                        if (bridges[frame.bridgeId] === acceptedBridge) bridges.remove(frame.bridgeId)
                    }
                    val exit = processSession?.exitCode
                    if (acceptedBridge == null && exit != null && exit.isCompleted && !exit.isCancelled) {
                        exit.getCompletionExceptionOrNull()?.let(::recordCleanup)
                    }
                }
                val cleanup = cleanupFailure
                val primary = primaryFailure
                val obsFailure = reportObservationFailure
                when {
                    primary != null -> cleanup?.let { primary.suppressOnce(it) }
                    cleanup is Error -> throw cleanup
                    cleanup != null && obsFailure != null -> obsFailure.suppressOnce(cleanup)
                    cleanup != null -> AcpHostLogger.warn {
                        "Failed closing ACP bridge '${frame.bridgeId}': ${formatMcpDiagnostic(cleanup, secrets)}"
                    }
                }
            }
        }
        val exitToReport = deferredProtocolFailure ?: reportObservationFailure?.let { obsFailure ->
            val message = buildString {
                append("ACP client '$executable' exited")
                append("\nFailed to read ACP exit code: ")
                append(formatMcpDiagnostic(obsFailure, secrets))
                acceptedBridge?.stderrTail?.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
            }
            AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
            AcpBridgeState.Exited(exitCode = null, message = message)
        }
        if (exitToReport != null) {
            currentCoroutineContext().ensureActive()
            val stillAttached = mutex.withLock {
                activeSession === binding && binding.canAccept() &&
                    localOwners[owner.binding.host.agentId] === owner && frame.bridgeId !in closing
            }
            if (stillAttached) {
                pushState(binding, frame.bridgeId, exitToReport, secrets)
            }
        }
    }

    suspend fun handleClose(frame: EnvironmentControlFrame.AcpBridgeClose) {
        val id = frame.bridgeId
        val (managed, report) = mutex.withLock {
            val current = activeSession?.takeIf { it.generation == frame.generation } ?: return
            if (id in closing) return
            val local = localOwners.values.firstOrNull { it.binding.bridgeId == id }
            local?.retire()
            val lifecycle = lifecycles[id]
            opening.remove(id)?.cancel()
            // Interrupt even a blocked Exited/Terminated send. Physical exit is still verified
            // below, after the lifecycle has completed its non-cancellable cleanup.
            lifecycle?.cancel()
            val report = hostScope.launch(start = CoroutineStart.LAZY) {
                reportTermination(current, id, lifecycle)
            }
            closing[id] = report
            bridges.remove(id) to report
        }
        managed?.let { stopClaimedBridge(it, BridgeStopSignal.RemoteClose) }
        report.start()
    }

    private suspend fun reportTermination(binding: SessionBinding, id: String, job: Job?) {
        val self = currentCoroutineContext()[Job]
        try {
            job?.join()
            val confirmed = mutex.withLock {
                if (lifecycles[id] === job) lifecycles.remove(id)
                forgetConfirmedExits()
                activeSession === binding && binding.canAccept() && id !in unconfirmed && id !in lifecycles
            }
            // Sending retires only this local slot. It is not a peer acknowledgement;
            // a repeated Close can report the same physical termination again.
            if (confirmed && pushState(binding, id, AcpBridgeState.Terminated, emptyList())) {
                mutex.withLock {
                    if (activeSession === binding && binding.canAccept() && closing[id] === self) {
                        localOwners.entries.removeAll { (_, slot) -> slot.retiring && slot.binding.bridgeId == id }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { if (closing[id] === self) closing.remove(id) }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun shutdownAndJoin(): Throwable? = withContext(NonCancellable) {
        var cleanupFailure: Throwable? = null
        val (toClose, toCancel, promptClosers) = mutex.withLock {
            activeSession = null
            localOwners.values.forEach { it.retire() }
            localOwners.clear()
            val probeJobs = activeProbes.values.toList()
            activeProbes.clear()
            val closers = localAcquires.values.mapNotNull { slot ->
                slot.staged?.assembler?.reset()
                slot.staged = null
                slot.activePrompt
            }
            val slotJobs = localAcquires.values.flatMap { slot ->
                slot.admission.seal(slot.call)
                listOfNotNull(slot.job, slot.activePrompt?.job) + slot.configJobs.values.map { it.job }
            }
            localAcquires.clear()
            Triple(takeBridges(), takeOpenings() + slotJobs + probeJobs, closers)
        }
        for (closer in promptClosers) {
            try {
                closer.creditWindow.close()
            } catch (cause: Throwable) {
                cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, cause)
            }
            try {
                closer.activeCall.updates.abortAndClear()
            } catch (cause: Throwable) {
                cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, cause)
            }
        }
        for (job in toCancel) {
            try {
                job.cancel()
            } catch (cause: Throwable) {
                cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, cause)
            }
        }
        for (bridge in toClose) {
            try {
                closeManagedBridge(bridge)
            } catch (cause: Throwable) {
                cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, cause)
            }
        }
        try {
            hostScope.coroutineContext[Job]?.cancelAndJoin()
        } catch (cause: Throwable) {
            cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, cause)
        }
        val unconfirmedIds = mutex.withLock {
            closing.clear()
            val failed = unconfirmed.filterValues { exit ->
                exit == null || !exit.isCompleted || exit.isCancelled || exit.getCompletionExceptionOrNull() != null
            }.keys.toList()
            forgetConfirmedExits()
            failed
        }
        if (unconfirmedIds.isNotEmpty()) {
            cleanupFailure = mergeAcpCleanupFailure(
                cleanupFailure,
                IllegalStateException("Unconfirmed ACP process termination for ${unconfirmedIds.joinToString()}"),
            )
        }
        try {
            processClient.close()
        } catch (failure: Throwable) {
            if (failure !is Error) {
                AcpHostLogger.warn { "Failed closing ACP process client: ${formatMcpDiagnostic(failure)}" }
            }
            cleanupFailure = mergeAcpCleanupFailure(cleanupFailure, failure)
        }
        cleanupFailure
    }

    private suspend fun pumpStdin(managed: ManagedBridge) {
        while (true) {
            when (val event = managed.stdinQueue.nextEvent()) {
                is StdinEvent.Data -> {
                    try {
                        val buffer = Buffer().apply { write(event.bytes) }
                        managed.session.stdin.write(buffer, buffer.size)
                        managed.session.stdin.flush()
                        event.flushed?.complete(Unit)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        currentCoroutineContext().ensureActive()
                        val diag = "Failed writing ACP stdin for bridge '${managed.bridgeId}': ${formatMcpDiagnostic(ex, managed.secrets)}"
                        AcpHostLogger.warn { diag }
                        if (!managed.session.exitCode.isCompleted) {
                            stopBridgeIfCurrent(managed.generation, managed.bridgeId, diag, expected = managed)
                        }
                        return
                    } finally {
                        if (event.flushed?.isCompleted == false) {
                            event.flushed.completeExceptionally(IllegalStateException("ACP stdin write was not confirmed"))
                        }
                    }
                }

                StdinEvent.GracefulClose -> {
                    try {
                        managed.session.stdin.close()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Process may already have closed its stdin pipe.
                    }
                    return
                }

                StdinEvent.Aborted -> return
            }
        }
    }

    private suspend fun drainStdoutAfterExit(
        managed: ManagedBridge,
        stdout: Deferred<StdoutPumpResult>,
    ): StdoutDrainOutcome {
        while (true) {
            if (stdout.isCompleted) return StdoutDrainOutcome.Completed(stdout.await())
            if (managed.stopSignal.isCompleted) return StdoutDrainOutcome.Stopped(managed.stopSignal.await())

            val snapshot = managed.stdoutPipeReadState.value
            val outcome = if (!snapshot.inPipeRead) {
                coroutineScope {
                    val stateChanged = async {
                        managed.stdoutPipeReadState.first { it.inPipeRead || it.readEpoch != snapshot.readEpoch }
                    }
                    try {
                        select<StdoutDrainOutcome?> {
                            stdout.onAwait { StdoutDrainOutcome.Completed(it) }
                            managed.stopSignal.onAwait { StdoutDrainOutcome.Stopped(it) }
                            stateChanged.onAwait { null }
                        }
                    } finally {
                        stateChanged.cancel()
                    }
                }
            } else {
                coroutineScope {
                    val readFinished = async {
                        managed.stdoutPipeReadState.first { !it.inPipeRead || it.readEpoch != snapshot.readEpoch }
                    }
                    val timeoutJob = async { delay(postExitPipeDrainTimeoutMillis) }
                    try {
                        select<StdoutDrainOutcome?> {
                            stdout.onAwait { StdoutDrainOutcome.Completed(it) }
                            managed.stopSignal.onAwait { StdoutDrainOutcome.Stopped(it) }
                            readFinished.onAwait { null }
                            timeoutJob.onAwait { StdoutDrainOutcome.TimedOutInPipeRead }
                        }
                    } finally {
                        readFinished.cancel()
                        timeoutJob.cancel()
                    }
                }
            }
            if (outcome != null) {
                if (outcome === StdoutDrainOutcome.TimedOutInPipeRead) {
                    if (stdout.isCompleted) return StdoutDrainOutcome.Completed(stdout.await())
                    if (managed.stopSignal.isCompleted) return StdoutDrainOutcome.Stopped(managed.stopSignal.await())
                    if (managed.stdoutPipeReadState.value != snapshot) continue
                }
                return outcome
            }
        }
    }

    private suspend fun drainStderrAfterExit(
        managed: ManagedBridge,
        stderr: Deferred<String?>,
    ): StderrDrainOutcome {
        if (stderr.isCompleted) return StderrDrainOutcome.Completed(stderr.await())
        if (managed.stopSignal.isCompleted) return StderrDrainOutcome.Stopped(managed.stopSignal.await())
        val outcome = coroutineScope {
            val timeoutJob = async { delay(postExitPipeDrainTimeoutMillis) }
            try {
                select<StderrDrainOutcome> {
                    stderr.onAwait { StderrDrainOutcome.Completed(it) }
                    managed.stopSignal.onAwait { StderrDrainOutcome.Stopped(it) }
                    timeoutJob.onAwait { StderrDrainOutcome.TimedOut }
                }
            } finally {
                timeoutJob.cancel()
            }
        }
        return if (outcome === StderrDrainOutcome.TimedOut) {
            when {
                stderr.isCompleted -> StderrDrainOutcome.Completed(stderr.await())
                managed.stopSignal.isCompleted -> StderrDrainOutcome.Stopped(managed.stopSignal.await())
                else -> StderrDrainOutcome.TimedOut
            }
        } else {
            outcome
        }
    }

    private suspend fun pumpStdout(managed: ManagedBridge): StdoutPumpResult {
        val buffer = Buffer()
        try {
            while (true) {
                managed.enterStdoutPipeRead()
                val read = try {
                    managed.session.stdout.readAtMostTo(buffer, AcpStreamMaxChunkBytes.toLong())
                } finally {
                    managed.exitStdoutPipeRead()
                }
                if (read == -1L) {
                    managed.local.finishOutput()
                    // Start the exit deadline at EOF, even if the last callback is suspended.
                    managed.stdinQueue.requestGracefulClose()
                    val finished = withTimeoutOrNull(StdinCloseDrainTimeoutMillis) {
                        managed.session.exitCode.join()
                        managed.local.awaitReader()
                    }
                    if (finished == null) {
                        val reason = "ACP stdout drain or process exit timed out"
                        managed.stopSignal.complete(BridgeStopSignal.ProtocolFailure(reason))
                        return StdoutPumpResult(cleanEof = false, error = reason)
                    }
                    return StdoutPumpResult(cleanEof = true)
                }
                if (read <= 0L) continue
                val bytes = buffer.readByteArray()
                if (bytes.isEmpty()) continue
                managed.local.accept(bytes)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            currentCoroutineContext().ensureActive()
            val message = "Failed reading ACP stdout: ${formatMcpDiagnostic(ex, managed.secrets)}"
            AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $message" }
            managed.local.closeUrgently()
            return StdoutPumpResult(cleanEof = false, error = message)
        }
    }

    private suspend fun stopBridgeIfCurrent(
        generation: ConnectionGeneration,
        bridgeId: String,
        reason: String,
        expected: ManagedBridge,
    ) {
        val managed = mutex.withLock {
            val binding = activeSession
            if (binding == null || binding.generation != generation) return@withLock null
            val current = bridges[bridgeId] ?: return@withLock null
            if (current !== expected) return@withLock null
            bridges.remove(bridgeId)
        } ?: return
        stopClaimedBridge(managed, BridgeStopSignal.ProtocolFailure(reason))
    }

    private suspend fun drainStderr(managed: ManagedBridge): String? {
        val buffer = Buffer()
        try {
            while (true) {
                val read = managed.session.stderr.readAtMostTo(buffer, 8192L)
                if (read == -1L) break
                if (read > 0L) managed.stderrTail.append(buffer.readByteArray(read.toInt()))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            currentCoroutineContext().ensureActive()
            val message = "Failed reading ACP stderr: ${formatMcpDiagnostic(ex, managed.secrets)}"
            AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $message" }
            return message
        }
        return null
    }

    private suspend fun pushState(
        binding: SessionBinding,
        bridgeId: String,
        state: AcpBridgeState,
        secrets: List<String>,
    ): Boolean {
        return try {
            // Use the existing Ready send budget for all bridge states, including WS queueing.
            withTimeoutOrNull(30.seconds) {
                binding.sendControl(
                    EnvironmentControlFrame.AcpBridgeStatePush(
                        generation = binding.generation,
                        bridgeId = bridgeId,
                        state = state,
                    ),
                )
                true
            } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpHostLogger.warn { "Failed sending ACP ${state::class.simpleName} for bridge '$bridgeId': ${formatMcpDiagnostic(failure, secrets)}" }
            false
        }
    }

    private fun takeBridges(): List<ManagedBridge> =
        bridges.values.toList().also { bridges.clear() }

    private fun takeOpenings(): List<Job> =
        opening.values.toList().also { opening.clear() }

    private fun takeOpening(bridgeId: String, slot: Job): Boolean {
        if (opening[bridgeId] !== slot) return false
        opening.remove(bridgeId)
        return true
    }

    private suspend fun claimNaturalExitOrAwaitStop(
        managed: ManagedBridge,
        binding: SessionBinding,
    ): BridgeStopSignal? {
        val (claimed, stillAttached) = mutex.withLock {
            if (bridges[managed.bridgeId] === managed) {
                bridges.remove(managed.bridgeId)
                true to (activeSession === binding)
            } else {
                false to (activeSession === binding)
            }
        }
        return when {
            !stillAttached -> BridgeStopSignal.SessionDetached
            claimed -> null
            else -> managed.stopSignal.await()
        }
    }

    private suspend fun stopClaimedBridge(
        managed: ManagedBridge,
        signal: BridgeStopSignal,
    ) {
        withContext(NonCancellable) {
            try {
                managed.stdinQueue.abortAndClear()
            } finally {
                managed.stopSignal.complete(signal)
            }
        }
    }

    private suspend fun closeManagedBridge(managed: ManagedBridge) {
        withContext(NonCancellable) {
            stopClaimedBridge(managed, BridgeStopSignal.SessionDetached)
            managed.lifecycle.cancelAndJoin()
        }
    }
}

private fun collectAcpDiagnosticSecrets(args: List<String>, environment: Map<String, String>): List<String> =
    environment.mapNotNull { (key, value) ->
        val quoted = value.replace("\\", "\\\\").replace("\"", "\\\"")
        value.takeIf { mcpCommandDiagnosticSecrets("$key=\"$quoted\"").isNotEmpty() }
    } + args.flatMapIndexed { index, argument ->
        val next = args.getOrNull(index + 1)
        mcpCommandDiagnosticSecrets(argument) +
            if (next != null && mcpCommandDiagnosticSecrets("$argument fixture-diagnostic-value").isNotEmpty()) {
                listOf(next)
            } else emptyList()
    }

private fun Throwable.hasUnconfirmedAcpRollback(): Boolean {
    val pending = ArrayDeque<Throwable>()
    val seen = mutableListOf<Throwable>()
    pending.addLast(this)
    while (pending.isNotEmpty()) {
        val current = pending.removeLast()
        if (current is ProcessRollbackUnconfirmed) return true
        if (seen.any { it === current }) continue
        seen.add(current)
        current.cause?.let { pending.addLast(it) }
        pending.addAll(current.suppressedExceptions)
    }
    return false
}

private fun mergeAcpCleanupFailure(current: Throwable?, next: Throwable): Throwable {
    if (current == null) return next
    current.suppressOnce(next)
    return current
}

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && suppressedExceptions.none { it === next } && next.suppressedExceptions.none { it === this }) {
        addSuppressed(next)
    }
}
