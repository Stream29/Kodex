package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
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
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.zlib.BlockCodecException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray

private val AcpHostLogger = KotlinLogging.logger {}

internal const val DefaultAcpStdinQueueMaxFrames: Int = 64
internal const val DefaultAcpStdinQueueMaxBytes: Long = 4L * 1024L * 1024L
private const val StdinCloseDrainTimeoutMillis: Long = 2_000L
internal const val DefaultPostExitPipeDrainTimeoutMillis: Long = 1_000L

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
 * Thin transparent stdio byte-stream bridge host on the device daemon.
 *
 * Agnostic to ACP v1 vs v2: reads bounded raw stdout chunks up to [AcpStreamMaxChunkBytes]
 * and delivers validated incoming raw chunks serially per bridge through a bounded FIFO
 * stdin queue so slow bridges never block the control loop and stdin writes stay ordered
 * with normal bridge close.
 */
internal class ClientAgentAcpHost(
    daemonScope: CoroutineScope,
    private val processClient: ProcessClient = daemonScope.ProcessClient(),
    private val maxStdinQueuedFrames: Int = DefaultAcpStdinQueueMaxFrames,
    private val maxStdinQueuedBytes: Long = DefaultAcpStdinQueueMaxBytes,
    private val stdoutCreditWindowChunks: Int = AcpStreamCreditWindowChunks,
    private val postExitPipeDrainTimeoutMillis: Long = DefaultPostExitPipeDrainTimeoutMillis,
) {
    private data class SessionBinding(
        val generation: ConnectionGeneration,
        val isAccepting: () -> Boolean,
        val sendControl: suspend (EnvironmentControlFrame) -> Unit,
        val sendAcpChunk: suspend (generation: ConnectionGeneration, bridgeId: String, chunk: ByteArray) -> Unit,
    ) {
        fun canAccept(): Boolean = isAccepting()
    }

    private sealed interface StdinEvent {
        class Data(val bytes: ByteArray) : StdinEvent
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
        private val queue = ArrayDeque<ByteArray>()
        private var queuedBytes: Long = 0L
        private var gracefulCloseRequested: Boolean = false
        private var aborted: Boolean = false
        private val wakeup = Channel<Unit>(Channel.CONFLATED)

        suspend fun tryEnqueue(chunk: ByteArray): StdinEnqueueResult {
            val result = lock.withLock {
                if (aborted || gracefulCloseRequested) return@withLock StdinEnqueueResult.Closed
                val size = chunk.size.toLong()
                val hasCapacity = queue.isEmpty() || (queue.size < maxFrames && queuedBytes + size <= maxBytes)
                if (!hasCapacity) return@withLock StdinEnqueueResult.Full
                queue.addLast(chunk)
                queuedBytes += size
                StdinEnqueueResult.Enqueued
            }
            if (result == StdinEnqueueResult.Enqueued) wakeup.trySend(Unit)
            return result
        }

        suspend fun requestGracefulClose() {
            lock.withLock {
                if (!aborted) gracefulCloseRequested = true
            }
            wakeup.trySend(Unit)
        }

        suspend fun abortAndClear() {
            lock.withLock {
                aborted = true
                queue.clear()
                queuedBytes = 0L
            }
            wakeup.close()
        }

        suspend fun nextEvent(): StdinEvent {
            while (true) {
                val event = lock.withLock {
                    when {
                        aborted -> StdinEvent.Aborted
                        queue.isNotEmpty() -> {
                            val chunk = queue.removeFirst()
                            queuedBytes -= chunk.size.toLong()
                            StdinEvent.Data(chunk)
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
        val stdoutCredit: StdoutCreditWindow,
    ) {
        val stderrTail = McpDiagnosticTail()
        val stopSignal = CompletableDeferred<BridgeStopSignal>()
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
    private val unconfirmed = mutableMapOf<String, Deferred<Int>>()
    private val closing = mutableSetOf<String>()
    private var activeSession: SessionBinding? = null

    // A pipe cleanup failure is not evidence either way. A later successful exit
    // observation can still discharge the barrier; failed observations cannot.
    private fun forgetConfirmedExits() {
        unconfirmed.entries.removeAll { (_, exit) -> exit.isCompleted && !exit.isCancelled }
    }

    suspend fun attachSession(
        generation: ConnectionGeneration,
        sendControl: suspend (EnvironmentControlFrame) -> Unit,
        sendAcpChunk: suspend (generation: ConnectionGeneration, bridgeId: String, chunk: ByteArray) -> Unit = { _, _, _ -> },
        isAccepting: () -> Boolean = { true },
    ) = sessionTransition.withLock {
        val different = mutex.withLock { activeSession?.generation != generation }
        if (different) drainSession()
        mutex.withLock {
            forgetConfirmedExits()
            check(unconfirmed.isEmpty()) { "Previous ACP process termination was not confirmed." }
            activeSession = SessionBinding(generation, isAccepting, sendControl, sendAcpChunk)
        }
    }

    suspend fun detachSession(generation: ConnectionGeneration) = sessionTransition.withLock {
        if (mutex.withLock { activeSession?.generation == generation }) drainSession()
    }

    private suspend fun drainSession() = withContext(NonCancellable) {
        val (toClose, jobs) = mutex.withLock {
            activeSession = null
            opening.clear()
            takeBridges() to lifecycles.values.toList()
        }
        toClose.forEach { stopClaimedBridge(it, BridgeStopSignal.SessionDetached) }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        mutex.withLock { lifecycles.clear() }
    }

    suspend fun cancelOpenings(generation: ConnectionGeneration) {
        val toCancel = mutex.withLock {
            if (activeSession?.generation != generation) return@withLock emptyList()
            takeOpenings()
        }
        toCancel.forEach { it.cancel() }
    }

    suspend fun hasLiveBridge(generation: ConnectionGeneration, bridgeId: String): Boolean =
        mutex.withLock {
            activeSession?.generation == generation && bridgeId in bridges
        }

    suspend fun handleOpen(frame: EnvironmentControlFrame.AcpBridgeOpen) {
        lateinit var slotJob: Job
        lateinit var binding: SessionBinding
        val admitted = mutex.withLock {
            val current = activeSession
            if (current == null || current.generation != frame.generation || !current.canAccept()) {
                return@withLock false
            }
            if (frame.bridgeId in lifecycles || frame.bridgeId in closing || frame.bridgeId in unconfirmed) {
                return@withLock false
            }
            binding = current
            slotJob = hostScope.launch(start = CoroutineStart.LAZY) {
                runOpeningBridge(frame, binding, currentCoroutineContext()[Job]!!)
            }
            opening[frame.bridgeId] = slotJob
            lifecycles[frame.bridgeId] = slotJob
            true
        }
        if (admitted) slotJob.start()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runOpeningBridge(
        frame: EnvironmentControlFrame.AcpBridgeOpen,
        binding: SessionBinding,
        slotJob: Job,
    ) {
        val secrets = frame.environment.mapNotNull { (key, value) ->
            val quoted = value.replace("\\", "\\\\").replace("\"", "\\\"")
            value.takeIf { mcpCommandDiagnosticSecrets("$key=\"$quoted\"").isNotEmpty() }
        } + frame.args.flatMapIndexed { index, argument ->
            val next = frame.args.getOrNull(index + 1)
            mcpCommandDiagnosticSecrets(argument) +
                if (next != null && mcpCommandDiagnosticSecrets("$argument fixture-diagnostic-value").isNotEmpty()) {
                    listOf(next)
                } else emptyList()
        }
        val executable = redactMcpDiagnostic(frame.command, secrets)
        var processSession: ProcessSession? = null
        var acceptedBridge: ManagedBridge? = null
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
                } else if (activeSession !== binding || !binding.canAccept()) {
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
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
                stdoutCredit = StdoutCreditWindow(stdoutCreditWindowChunks),
            )
            val accepted = mutex.withLock {
                if (!takeOpening(frame.bridgeId, slotJob) || activeSession !== binding || !binding.canAccept()) {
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
                                managed.stdoutCredit.close()
                            } else {
                                managed.stopSignal.complete(BridgeStopSignal.SessionDetached)
                                managed.stdoutCredit.close()
                            }
                        }
                    }
                    // Report Ready before forwarding stdout or reporting a very fast exit.
                    pushState(binding, frame.bridgeId, AcpBridgeState.Ready, secrets)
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

                    val outcome = select<BridgeRunOutcome> {
                        managed.stopSignal.onAwait { BridgeRunOutcome.Stopped(it) }
                        exitObserver.onAwait { BridgeRunOutcome.ProcessExited(it) }
                    }
                    // The process may have exited while stdout still waits for credit.
                    // Keep observing teardown through both drains; finally cancels all pumps.

                    when (outcome) {
                        is BridgeRunOutcome.ProcessExited -> {
                            val rawExitCode = outcome.observation.code
                            val obsFailure = outcome.observation.failure
                            if (obsFailure != null) {
                                // Exit observation failed while process may still be alive: skip pipe drain.
                                managed.stdinQueue.abortAndClear()
                                managed.stdoutCredit.close()
                                exitObservationFailure = obsFailure
                            } else {
                                managed.stdinQueue.abortAndClear()
                                stdinWriter.cancel()
                                // A grandchild can keep inherited pipes open after the ACP process exits.
                                // Apply the inherited-pipe timeout only while blocked in an OS pipe read,
                                // never while waiting for d2c credit, and honor stopSignal immediately.
                                val stdoutDrain = drainStdoutAfterExit(managed, stdout)
                                if (stdoutDrain !is StdoutDrainOutcome.Completed) {
                                    managed.stdoutCredit.close()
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
                                            when (stdoutDrain) {
                                                StdoutDrainOutcome.TimedOutInPipeRead -> {
                                                    append("\nTimed out draining ACP stdout pipe after exit")
                                                    if (rawExitCode == 0) {
                                                        append(" (suppressing clean exitCode=0 because stdout did not reach EOF)")
                                                    }
                                                }
                                                is StdoutDrainOutcome.Completed -> {
                                                    stdoutDrain.result.error?.let { append("\n").append(it) }
                                                    if (!stdoutDrain.result.cleanEof) {
                                                        append("\nACP stdout did not reach clean EOF")
                                                        if (rawExitCode == 0) {
                                                            append(" (suppressing clean exitCode=0)")
                                                        }
                                                    }
                                                }
                                                is StdoutDrainOutcome.Stopped -> Unit
                                            }
                                            when (stderrDrain) {
                                                StderrDrainOutcome.TimedOut -> append("\nTimed out draining ACP stderr pipe after exit")
                                                is StderrDrainOutcome.Completed -> stderrDrain.error?.let { append("\n").append(it) }
                                                is StderrDrainOutcome.Stopped, null -> Unit
                                            }
                                            managed.stderrTail.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
                                        }
                                        AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
                                        pushState(binding, frame.bridgeId, AcpBridgeState.Exited(reportedExitCode, message), secrets)
                                    }
                                }
                            }
                        }

                        is BridgeRunOutcome.Stopped -> {
                            when (val signal = outcome.signal) {
                                BridgeStopSignal.RemoteClose -> {
                                    val drained = withTimeoutOrNull(StdinCloseDrainTimeoutMillis) { stdinWriter.join() }
                                    if (drained == null) managed.stdinQueue.abortAndClear()
                                }

                                is BridgeStopSignal.ProtocolFailure -> {
                                    AcpHostLogger.warn { "Bridge '${frame.bridgeId}' terminated: ${signal.reason}" }
                                    deferredProtocolFailure = AcpBridgeState.Exited(exitCode = null, message = signal.reason)
                                }

                                BridgeStopSignal.SessionDetached -> Unit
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
                try {
                    acceptedBridge?.stdinQueue?.abortAndClear()
                } catch (failure: Throwable) {
                    recordCleanup(failure)
                }
                try {
                    acceptedBridge?.stdoutCredit?.close()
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
                        if (lifecycles[frame.bridgeId] === slotJob) lifecycles.remove(frame.bridgeId)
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
            val stillAttached = mutex.withLock { activeSession === binding && binding.canAccept() }
            if (stillAttached) {
                pushState(binding, frame.bridgeId, exitToReport, secrets)
            }
        }
    }

    suspend fun handleChunk(
        generation: ConnectionGeneration,
        bridgeId: String,
        chunk: ByteArray,
    ) {
        if (chunk.isEmpty()) {
            failBridge(generation, bridgeId, "Empty ACP chunk for bridge '$bridgeId'")
            return
        }
        if (chunk.size > AcpStreamMaxChunkBytes) {
            failBridge(generation, bridgeId, "ACP chunk exceeds $AcpStreamMaxChunkBytes bytes for bridge '$bridgeId'")
            return
        }
        val managed = mutex.withLock {
            val binding = activeSession
            if (binding == null || binding.generation != generation) return@withLock null
            bridges[bridgeId]
        } ?: return

        when (managed.stdinQueue.tryEnqueue(chunk)) {
            StdinEnqueueResult.Enqueued, StdinEnqueueResult.Closed -> Unit
            StdinEnqueueResult.Full -> failBridgeIfCurrent(
                generation = generation,
                bridgeId = bridgeId,
                reason = "ACP stdin queue overflow for bridge '$bridgeId'",
                expected = managed,
            )
        }
    }

    suspend fun handleAck(frame: EnvironmentControlFrame.AcpBridgeAck) {
        val managed = mutex.withLock {
            val binding = activeSession
            if (binding == null || binding.generation != frame.generation) return@withLock null
            bridges[frame.bridgeId]
        } ?: return
        managed.stdoutCredit.recordAck(frame.ackedChunks)
    }

    suspend fun failBridge(
        generation: ConnectionGeneration,
        bridgeId: String,
        reason: String,
    ): Boolean = failBridgeIfCurrent(generation, bridgeId, reason, expected = null)

    private suspend fun failBridgeIfCurrent(
        generation: ConnectionGeneration,
        bridgeId: String,
        reason: String,
        expected: ManagedBridge?,
    ): Boolean {
        val managed = mutex.withLock {
            val binding = activeSession
            if (binding == null || binding.generation != generation) return@withLock null
            val current = bridges[bridgeId] ?: return@withLock null
            if (expected != null && current !== expected) return@withLock null
            bridges.remove(bridgeId)
        } ?: return false
        stopClaimedBridge(managed, BridgeStopSignal.ProtocolFailure(reason))
        return true
    }

    suspend fun handleClose(frame: EnvironmentControlFrame.AcpBridgeClose) {
        val id = frame.bridgeId
        val (binding, job, managed) = mutex.withLock {
            val current = activeSession?.takeIf { it.generation == frame.generation } ?: return
            if (!closing.add(id)) return
            val lifecycle = lifecycles[id]
            opening.remove(id)?.cancel()
            Triple(current, lifecycle, bridges.remove(id))
        }
        managed?.let { stopClaimedBridge(it, BridgeStopSignal.RemoteClose) }
        hostScope.launch {
            try {
                job?.join()
                val confirmed = mutex.withLock {
                    if (lifecycles[id] === job) lifecycles.remove(id)
                    forgetConfirmedExits()
                    activeSession === binding && binding.canAccept() && id !in unconfirmed && id !in lifecycles
                }
                if (confirmed) pushState(binding, id, AcpBridgeState.Terminated, emptyList())
            } finally {
                withContext(NonCancellable) { mutex.withLock { closing.remove(id) } }
            }
        }
    }

    suspend fun shutdownAndJoin() {
        withContext(NonCancellable) {
            val (toClose, toCancel) = mutex.withLock {
                activeSession = null
                takeBridges() to takeOpenings()
            }
            toCancel.forEach { it.cancel() }
            toClose.forEach { closeManagedBridge(it) }
            hostScope.coroutineContext[Job]?.cancelAndJoin()
            runCatching { processClient.close() }.onFailure { failure ->
                AcpHostLogger.warn { "Failed closing ACP process client: ${formatMcpDiagnostic(failure)}" }
            }
        }
    }

    private suspend fun pumpStdin(managed: ManagedBridge) {
        while (true) {
            when (val event = managed.stdinQueue.nextEvent()) {
                is StdinEvent.Data -> {
                    try {
                        val buffer = Buffer().apply { write(event.bytes) }
                        managed.session.stdin.write(buffer, buffer.size)
                        managed.session.stdin.flush()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        currentCoroutineContext().ensureActive()
                        val diag = "Failed writing ACP stdin for bridge '${managed.bridgeId}': ${formatMcpDiagnostic(ex, managed.secrets)}"
                        AcpHostLogger.warn { diag }
                        if (!managed.session.exitCode.isCompleted) {
                            failBridgeIfCurrent(managed.generation, managed.bridgeId, diag, expected = managed)
                        }
                        return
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
                if (read == -1L) return StdoutPumpResult(cleanEof = true)
                if (read <= 0L) continue
                val bytes = buffer.readByteArray()
                if (bytes.isEmpty()) continue
                if (!managed.stdoutCredit.awaitAndConsumePermit()) {
                    return StdoutPumpResult(cleanEof = false, error = "ACP stdout credit window closed before EOF")
                }
                val binding = mutex.withLock { activeSession?.takeIf { bridges[managed.bridgeId] === managed } }
                if (binding == null) {
                    return StdoutPumpResult(cleanEof = false, error = "ACP bridge detached while forwarding stdout")
                }
                try {
                    binding.sendAcpChunk(binding.generation, managed.bridgeId, bytes)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: BlockCodecException) {
                    currentCoroutineContext().ensureActive()
                    val reason = "ACP stdout compression failed (${failure.kind}) for bridge '${managed.bridgeId}'"
                    AcpHostLogger.warn { reason }
                    failBridgeIfCurrent(managed.generation, managed.bridgeId, reason, expected = managed)
                    return StdoutPumpResult(cleanEof = false, error = reason)
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    val sendFailure = "Failed sending ACP stdout: ${formatMcpDiagnostic(failure, managed.secrets)}"
                    AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $sendFailure" }
                    return StdoutPumpResult(cleanEof = false, error = sendFailure)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            currentCoroutineContext().ensureActive()
            val message = "Failed reading ACP stdout: ${formatMcpDiagnostic(ex, managed.secrets)}"
            AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $message" }
            return StdoutPumpResult(cleanEof = false, error = message)
        }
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
    ) {
        try {
            binding.sendControl(
                EnvironmentControlFrame.AcpBridgeStatePush(
                    generation = binding.generation,
                    bridgeId = bridgeId,
                    state = state,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpHostLogger.warn { "Failed sending ACP ${state::class.simpleName} for bridge '$bridgeId': ${formatMcpDiagnostic(failure, secrets)}" }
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
                if (signal === BridgeStopSignal.RemoteClose) {
                    managed.stdinQueue.requestGracefulClose()
                } else {
                    managed.stdinQueue.abortAndClear()
                }
            } finally {
                try {
                    managed.stdoutCredit.close()
                } finally {
                    managed.stopSignal.complete(signal)
                }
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

private fun Throwable.suppressOnce(next: Throwable) {
    if (next !== this && suppressedExceptions.none { it === next } && next.suppressedExceptions.none { it === this }) {
        addSuppressed(next)
    }
}
