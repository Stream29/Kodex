package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AcpBridgeState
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private val AcpHostLogger = KotlinLogging.logger {}

private const val AcpStreamChunkMaxBytes: Int = 64 * 1024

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

/** Lightweight PATH probe for `agy` without spawning a subprocess. */
internal fun isAgyExecutableAvailableOnPath(
    osPlatform: OsPlatform,
    pathEnv: String? = environmentVariable("PATH"),
): Boolean {
    val rawPath = pathEnv?.takeIf { it.isNotBlank() } ?: return false
    val separator = if (osPlatform == OsPlatform.Windows) ';' else ':'
    val candidates = if (osPlatform == OsPlatform.Windows) {
        listOf("agy.exe", "agy.cmd", "agy.bat", "agy")
    } else {
        listOf("agy")
    }
    for (dir in rawPath.split(separator)) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        for (name in candidates) {
            val filePath = Path(trimmed, name)
            val meta = try {
                SystemFileSystem.metadataOrNull(filePath)
            } catch (failure: Exception) {
                AcpHostLogger.warn { "ACP PATH probe for $filePath failed: ${formatMcpDiagnostic(failure)}" }
                null
            }
            if (meta != null && meta.isRegularFile) {
                return true
            }
        }
    }
    return false
}

/**
 * Thin transparent stdio byte-stream bridge host on the device daemon.
 *
 * Agnostic to ACP v1 vs v2: splits stdout into bounded [EnvironmentControlFrame.AcpStreamChunk]
 * frames and writes incoming chunks directly to stdin.
 */
@OptIn(ExperimentalEncodingApi::class)
internal class ClientAgentAcpHost(
    daemonScope: CoroutineScope,
    private val processClient: ProcessClient = daemonScope.ProcessClient(),
) {
    private data class SessionBinding(
        val generation: ConnectionGeneration,
        val sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    )

    private class ManagedBridge(
        val bridgeId: String,
        val session: ProcessSession,
        val lifecycle: Job,
        val secrets: List<String>,
        val stdinMutex: Mutex = Mutex(),
    ) {
        val stderrTail = McpDiagnosticTail()
    }

    private val hostScope = daemonScope.supervisorChildScope()
    private val mutex = Mutex()
    private val bridges = linkedMapOf<String, ManagedBridge>()
    private val opening = mutableMapOf<String, Any>()
    private var activeSession: SessionBinding? = null

    suspend fun attachSession(
        generation: ConnectionGeneration,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    ) {
        val stale = mutex.withLock {
            val stale = if (activeSession?.generation != generation) takeBridges() else emptyList()
            activeSession = SessionBinding(generation, sendFrame)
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

            val managed = ManagedBridge(frame.bridgeId, processSession, currentCoroutineContext()[Job]!!, secrets)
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
                    var exitFailure: String? = null
                    val exitCode = try {
                        processSession.exitCode.await()
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        exitFailure = "Failed to read ACP exit code: ${formatMcpDiagnostic(failure, secrets)}"
                        null
                    }
                    // A grandchild can keep inherited pipes open after the ACP process exits.
                    val drained = withTimeoutOrNull(1_000) { listOfNotNull(stdout.await(), stderr.await()) }
                    if (drained == null) {
                        stdout.cancelAndJoin()
                        stderr.cancelAndJoin()
                    }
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
                    pushState(binding, frame.bridgeId, AcpBridgeState.Exited(exitCode, message), secrets)
                }
            } finally {
                withContext(NonCancellable) {
                    try {
                        processSession.closeAndJoin()
                    } catch (failure: Exception) {
                        AcpHostLogger.warn { "Failed closing ACP bridge '${frame.bridgeId}': ${formatMcpDiagnostic(failure, secrets)}" }
                    } finally {
                        mutex.withLock {
                            takeOpening(frame.bridgeId, slot)
                            if (bridges[frame.bridgeId] === managed) bridges.remove(frame.bridgeId)
                        }
                    }
                }
            }
        }
    }

    fun handleChunk(frame: EnvironmentControlFrame.AcpStreamChunk) {
        hostScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val managed = mutex.withLock {
                val binding = activeSession
                if (binding == null || binding.generation != frame.generation) return@withLock null
                bridges[frame.bridgeId]
            } ?: return@launch

            val bytes = try {
                Base64.decode(frame.dataBase64)
            } catch (ex: IllegalArgumentException) {
                AcpHostLogger.warn { "Invalid base64 AcpStreamChunk for bridge '${frame.bridgeId}': ${formatMcpDiagnostic(ex, managed.secrets)}" }
                return@launch
            }
            if (bytes.isEmpty()) return@launch

            managed.stdinMutex.withLock {
                try {
                    val buffer = Buffer().apply { write(bytes) }
                    managed.session.stdin.write(buffer, buffer.size)
                    managed.session.stdin.flush()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ex: Exception) {
                    AcpHostLogger.warn { "Failed writing AcpStreamChunk to bridge '${frame.bridgeId}': ${formatMcpDiagnostic(ex, managed.secrets)}" }
                }
            }
        }
    }

    suspend fun handleClose(frame: EnvironmentControlFrame.AcpBridgeClose) {
        val managed = mutex.withLock {
            if (activeSession?.generation != frame.generation) return
            opening.remove(frame.bridgeId)
            bridges.remove(frame.bridgeId)
        } ?: return
        hostScope.launch { closeManagedBridge(managed) }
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

    private suspend fun pumpStdout(managed: ManagedBridge): String? {
        val buffer = Buffer()
        var sendFailure: String? = null
        try {
            while (true) {
                val read = managed.session.stdout.readAtMostTo(buffer, AcpStreamChunkMaxBytes.toLong())
                if (read == -1L) break
                if (read <= 0L) continue
                val bytes = buffer.readByteArray()
                val binding = mutex.withLock { activeSession?.takeIf { bridges[managed.bridgeId] === managed } } ?: continue
                if (sendFailure == null) {
                    try {
                        binding.sendFrame(
                            EnvironmentControlFrame.AcpStreamChunk(
                                generation = binding.generation,
                                bridgeId = managed.bridgeId,
                                dataBase64 = Base64.encode(bytes),
                            ),
                        )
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
            binding.sendFrame(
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
        withContext(NonCancellable) { managed.lifecycle.cancelAndJoin() }
    }
}
