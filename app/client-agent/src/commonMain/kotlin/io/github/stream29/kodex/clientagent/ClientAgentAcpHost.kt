package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpDiagnosticTail
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.mcpCommandDiagnosticSecrets
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.zlib.BlockCodecException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

/** A native POSIX child can report exec failure only as exit 127. Check what the OS can still tell us. */
internal expect fun acpExecutableAccessError(path: String): String?

private fun acpExecutableLookupFailure(executable: String, environment: Map<String, String>): String? {
    if (currentOsPlatform() == OsPlatform.Windows) return null
    if ('/' in executable) return acpExecutableAccessError(executable)
    val searchPath = environment["PATH"] ?: environmentVariable("PATH") ?: "/bin:/usr/bin"
    val errors = linkedSetOf<String>()
    for (dir in searchPath.split(':')) {
        val candidate = if (dir.isEmpty()) executable else "$dir/$executable"
        errors += acpExecutableAccessError(candidate) ?: return null
    }
    return errors.takeIf { it.isNotEmpty() }?.joinToString("; ", prefix = "PATH lookup: ")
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
) {
    private data class SessionBinding(
        val generation: ConnectionGeneration,
        val sendControl: suspend (EnvironmentControlFrame) -> Unit,
        val sendAcpChunk: suspend (generation: ConnectionGeneration, bridgeId: String, chunk: ByteArray) -> Unit,
    )

    private sealed interface StdinEvent {
        class Data(val bytes: ByteArray) : StdinEvent
        data object GracefulClose : StdinEvent
        data object Aborted : StdinEvent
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

        suspend fun tryEnqueue(chunk: ByteArray): Boolean {
            val enqueued = lock.withLock {
                if (aborted || gracefulCloseRequested) return@withLock false
                val size = chunk.size.toLong()
                val hasCapacity = queue.isEmpty() || (queue.size < maxFrames && queuedBytes + size <= maxBytes)
                if (!hasCapacity) return@withLock false
                queue.addLast(chunk)
                queuedBytes += size
                true
            }
            if (enqueued) wakeup.trySend(Unit)
            return enqueued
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
        val failure: String?,
    )

    private sealed interface BridgeRunOutcome {
        data class Stopped(val signal: BridgeStopSignal) : BridgeRunOutcome
        data class ProcessExited(val observation: ProcessExitObservation) : BridgeRunOutcome
    }

    private class ManagedBridge(
        val bridgeId: String,
        val session: ProcessSession,
        val lifecycle: Job,
        val secrets: List<String>,
        val stdinQueue: BoundedStdinQueue,
    ) {
        val stderrTail = McpDiagnosticTail()
        val stopSignal = CompletableDeferred<BridgeStopSignal>()
        private val exitReportMutex = Mutex()
        private var exitReported: Boolean = false

        suspend fun claimExitReport(): Boolean = exitReportMutex.withLock {
            if (exitReported) {
                false
            } else {
                exitReported = true
                true
            }
        }
    }

    private val hostScope = daemonScope.supervisorChildScope()
    private val mutex = Mutex()
    private val bridges = linkedMapOf<String, ManagedBridge>()
    private val opening = mutableMapOf<String, Any>()
    private var activeSession: SessionBinding? = null

    suspend fun attachSession(
        generation: ConnectionGeneration,
        sendControl: suspend (EnvironmentControlFrame) -> Unit,
        sendAcpChunk: suspend (generation: ConnectionGeneration, bridgeId: String, chunk: ByteArray) -> Unit = { _, _, _ -> },
    ) {
        val stale = mutex.withLock {
            val stale = if (activeSession?.generation != generation) takeBridges() else emptyList()
            activeSession = SessionBinding(generation, sendControl, sendAcpChunk)
            stale
        }
        stale.forEach { closeManagedBridge(it) }
    }

    suspend fun detachSession(generation: ConnectionGeneration) {
        val toClose = mutex.withLock {
            if (activeSession?.generation != generation) return
            activeSession = null
            takeBridges()
        }
        toClose.forEach { closeManagedBridge(it) }
    }

    suspend fun hasLiveBridge(generation: ConnectionGeneration, bridgeId: String): Boolean =
        mutex.withLock {
            activeSession?.generation == generation && bridgeId in bridges
        }

    suspend fun handleOpen(frame: EnvironmentControlFrame.AcpBridgeOpen) {
        val slot = Any()
        val binding = mutex.withLock {
            val current = activeSession?.takeIf { it.generation == frame.generation } ?: return
            if (frame.bridgeId in opening || frame.bridgeId in bridges) return
            opening[frame.bridgeId] = slot
            current
        }
        hostScope.launch {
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
            val processSession = try {
                // Do not pass the daemon's own connection token or a stale Agent CLI target.
                val environment = frame.environment + ("KODEX_AGENT_TOKEN" to "")
                val scopedEnvironment = if ("KODEX_ACP_SESSION_ID" in frame.environment) {
                    environment + ("KODEX_AGENT_ID" to "")
                } else environment
                processClient.start(
                    ProcessCommand(executable = frame.command, arguments = frame.args, environment = scopedEnvironment),
                )
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { mutex.withLock { takeOpening(frame.bridgeId, slot) } }
                throw cancelled
            } catch (failure: Exception) {
                val message = "Failed to start ACP client '$executable': ${formatMcpDiagnostic(failure, secrets)}"
                AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
                if (mutex.withLock { takeOpening(frame.bridgeId, slot) }) {
                    pushState(binding, frame.bridgeId, AcpBridgeState.Exited(message = message), secrets)
                }
                return@launch
            }

            val managed = ManagedBridge(
                bridgeId = frame.bridgeId,
                session = processSession,
                lifecycle = currentCoroutineContext()[Job]!!,
                secrets = secrets,
                stdinQueue = BoundedStdinQueue(maxStdinQueuedFrames, maxStdinQueuedBytes),
            )
            var protocolFailureExit: AcpBridgeState.Exited? = null
            try {
                val accepted = mutex.withLock {
                    takeOpening(frame.bridgeId, slot).also { if (it) bridges[frame.bridgeId] = managed }
                }
                if (!accepted) return@launch
                coroutineScope {
                    val stderr = async { drainStderr(managed) }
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
                            ProcessExitObservation(
                                code = null,
                                failure = "Failed to read ACP exit code: ${formatMcpDiagnostic(failure, secrets)}",
                            )
                        }
                    }

                    val outcome = select<BridgeRunOutcome> {
                        managed.stopSignal.onAwait { BridgeRunOutcome.Stopped(it) }
                        exitObserver.onAwait { BridgeRunOutcome.ProcessExited(it) }
                    }

                    when (outcome) {
                        is BridgeRunOutcome.ProcessExited -> {
                            managed.stdinQueue.abortAndClear()
                            stdinWriter.cancelAndJoin()
                            // A grandchild can keep inherited pipes open after the ACP process exits.
                            val drained = withTimeoutOrNull(1_000) { listOfNotNull(stdout.await(), stderr.await()) }
                            if (drained == null) {
                                stdout.cancelAndJoin()
                                stderr.cancelAndJoin()
                            }
                            val racedStop = if (managed.stopSignal.isCompleted) managed.stopSignal.await() else null
                            when (racedStop) {
                                BridgeStopSignal.RemoteClose,
                                BridgeStopSignal.SessionDetached,
                                -> Unit

                                is BridgeStopSignal.ProtocolFailure -> {
                                    protocolFailureExit = AcpBridgeState.Exited(
                                        exitCode = outcome.observation.code,
                                        message = racedStop.reason,
                                    )
                                }

                                null -> {
                                    val exitCode = outcome.observation.code
                                    val exitFailure = outcome.observation.failure
                                    val lookupFailure = if (exitCode == 127) {
                                        acpExecutableLookupFailure(frame.command, frame.environment)
                                    } else null
                                    val message = buildString {
                                        append("ACP client '$executable' exited")
                                        if (exitCode != null) append(" with code $exitCode")
                                        lookupFailure?.let { append("\nExecutable lookup after exit: ").append(it) }
                                        exitFailure?.let { append("\n").append(it) }
                                        if (drained == null) append("\nTimed out draining ACP process streams after exit")
                                        else drained.forEach { append("\n").append(it) }
                                        managed.stderrTail.render(secrets)?.let { append("\nstderr tail:\n").append(it) }
                                    }
                                    AcpHostLogger.warn { "Bridge '${frame.bridgeId}': $message" }
                                    if (managed.claimExitReport()) {
                                        pushState(binding, frame.bridgeId, AcpBridgeState.Exited(exitCode, message), secrets)
                                    }
                                }
                            }
                        }

                        is BridgeRunOutcome.Stopped -> {
                            exitObserver.cancel()
                            when (val signal = outcome.signal) {
                                BridgeStopSignal.RemoteClose -> {
                                    managed.stdinQueue.requestGracefulClose()
                                    val drained = withTimeoutOrNull(StdinCloseDrainTimeoutMillis) { stdinWriter.join() }
                                    if (drained == null) {
                                        managed.stdinQueue.abortAndClear()
                                        stdinWriter.cancelAndJoin()
                                    }
                                    stdout.cancelAndJoin()
                                    stderr.cancelAndJoin()
                                }

                                is BridgeStopSignal.ProtocolFailure -> {
                                    managed.stdinQueue.abortAndClear()
                                    stdinWriter.cancelAndJoin()
                                    stdout.cancelAndJoin()
                                    stderr.cancelAndJoin()
                                    AcpHostLogger.warn { "Bridge '${frame.bridgeId}' terminated: ${signal.reason}" }
                                    protocolFailureExit = AcpBridgeState.Exited(exitCode = null, message = signal.reason)
                                }

                                BridgeStopSignal.SessionDetached -> {
                                    managed.stdinQueue.abortAndClear()
                                    stdinWriter.cancelAndJoin()
                                    stdout.cancelAndJoin()
                                    stderr.cancelAndJoin()
                                }
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    managed.stdinQueue.abortAndClear()
                    try {
                        processSession.closeAndJoin()
                    } catch (failure: Exception) {
                        AcpHostLogger.warn { "Failed closing ACP bridge '${frame.bridgeId}': ${formatMcpDiagnostic(failure, secrets)}" }
                    } finally {
                        val stillAttached = mutex.withLock {
                            takeOpening(frame.bridgeId, slot)
                            if (bridges[frame.bridgeId] === managed) bridges.remove(frame.bridgeId)
                            activeSession === binding
                        }
                        val failureExit = protocolFailureExit
                        if (failureExit != null && stillAttached && managed.claimExitReport()) {
                            pushState(binding, frame.bridgeId, failureExit, secrets)
                        }
                    }
                }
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

        if (!managed.stdinQueue.tryEnqueue(chunk)) {
            failBridge(generation, bridgeId, "ACP stdin queue overflow for bridge '$bridgeId'")
        }
    }

    suspend fun failBridge(
        generation: ConnectionGeneration,
        bridgeId: String,
        reason: String,
    ): Boolean {
        val managed = mutex.withLock {
            val binding = activeSession
            if (binding == null || binding.generation != generation) return@withLock null
            bridges.remove(bridgeId)
        } ?: return false
        managed.stdinQueue.abortAndClear()
        managed.stopSignal.complete(BridgeStopSignal.ProtocolFailure(reason))
        return true
    }

    suspend fun handleClose(frame: EnvironmentControlFrame.AcpBridgeClose) {
        val managed = mutex.withLock {
            if (activeSession?.generation != frame.generation) return
            opening.remove(frame.bridgeId)
            bridges.remove(frame.bridgeId)
        } ?: return
        managed.stdinQueue.requestGracefulClose()
        managed.stopSignal.complete(BridgeStopSignal.RemoteClose)
    }

    suspend fun shutdownAndJoin() {
        withContext(NonCancellable) {
            val toClose = mutex.withLock {
                activeSession = null
                takeBridges()
            }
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
                        val diag = "Failed writing ACP stdin for bridge '${managed.bridgeId}': ${formatMcpDiagnostic(ex, managed.secrets)}"
                        AcpHostLogger.warn { diag }
                        if (!managed.session.exitCode.isCompleted) {
                            managed.stdinQueue.abortAndClear()
                            mutex.withLock {
                                if (bridges[managed.bridgeId] === managed) bridges.remove(managed.bridgeId)
                            }
                            managed.stopSignal.complete(BridgeStopSignal.ProtocolFailure(diag))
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

    private suspend fun pumpStdout(managed: ManagedBridge): String? {
        val buffer = Buffer()
        var sendFailure: String? = null
        try {
            while (true) {
                val read = managed.session.stdout.readAtMostTo(buffer, AcpStreamMaxChunkBytes.toLong())
                if (read == -1L) break
                if (read <= 0L) continue
                val bytes = buffer.readByteArray()
                if (bytes.isEmpty()) continue
                val binding = mutex.withLock { activeSession?.takeIf { bridges[managed.bridgeId] === managed } } ?: continue
                if (sendFailure == null) {
                    try {
                        binding.sendAcpChunk(binding.generation, managed.bridgeId, bytes)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: BlockCodecException) {
                        val reason = "ACP stdout compression failed (${failure.kind}) for bridge '${managed.bridgeId}'"
                        AcpHostLogger.warn { reason }
                        managed.stdinQueue.abortAndClear()
                        mutex.withLock {
                            if (bridges[managed.bridgeId] === managed) bridges.remove(managed.bridgeId)
                        }
                        managed.stopSignal.complete(BridgeStopSignal.ProtocolFailure(reason))
                        return reason
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        sendFailure = "Failed sending ACP stdout: ${formatMcpDiagnostic(failure, managed.secrets)}"
                        AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $sendFailure" }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            val message = "Failed reading ACP stdout: ${formatMcpDiagnostic(ex, managed.secrets)}"
            AcpHostLogger.warn { "Bridge '${managed.bridgeId}': $message" }
            return listOfNotNull(sendFailure, message).joinToString("\n")
        }
        return sendFailure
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
        bridges.values.toList().also { bridges.clear(); opening.clear() }

    private fun takeOpening(bridgeId: String, slot: Any): Boolean {
        if (opening[bridgeId] !== slot) return false
        opening.remove(bridgeId)
        return true
    }

    private suspend fun closeManagedBridge(managed: ManagedBridge) {
        withContext(NonCancellable) {
            managed.stdinQueue.abortAndClear()
            managed.stopSignal.complete(BridgeStopSignal.SessionDetached)
            managed.lifecycle.cancelAndJoin()
        }
    }
}
