package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.OsPlatform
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private val AcpHostLogger = KotlinLogging.logger {}

private const val AcpStreamChunkMaxBytes: Int = 64 * 1024

internal fun defaultAgyAcpProcessCommand(): ProcessCommand = ProcessCommand(
    executable = "agy",
    arguments = listOf("acp", "--dangerously-skip-permissions"),
)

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
            val meta = runCatching { SystemFileSystem.metadataOrNull(filePath) }.getOrNull()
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
    private val commandFactory: () -> ProcessCommand = ::defaultAgyAcpProcessCommand,
) {
    private data class SessionBinding(
        val generation: ConnectionGeneration,
        val sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    )

    private class ManagedBridge(
        val bridgeId: String,
        val session: ProcessSession,
        val stdinMutex: Mutex = Mutex(),
        var stdoutJob: Job? = null,
        var stderrJob: Job? = null,
        var exitJob: Job? = null,
    )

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
            val processSession = try {
                val command = frame.command?.takeIf { it.isNotBlank() }
                    ?.let { ProcessCommand(executable = it, arguments = frame.args) }
                    ?: commandFactory()
                val environment = command.environment + frame.environment + ("KODEX_AGENT_TOKEN" to "")
                // Do not pass the daemon's own connection token or a stale Agent CLI target.
                val scopedEnvironment = if ("KODEX_ACP_SESSION_ID" in frame.environment) environment + ("KODEX_AGENT_ID" to "")
                    else environment
                processClient.start(command.copy(environment = scopedEnvironment))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (mutex.withLock { takeOpening(frame.bridgeId, slot) }) {
                    AcpHostLogger.warn { "Failed to start ACP bridge '${frame.bridgeId}'" }
                    pushState(binding, frame.bridgeId, AcpBridgeState.Exited(null, "Failed to start ACP client"))
                }
                return@launch
            }

            val managed = ManagedBridge(frame.bridgeId, processSession)
            val accepted = withContext(NonCancellable) {
                mutex.withLock {
                    takeOpening(frame.bridgeId, slot).also { if (it) bridges[frame.bridgeId] = managed }
                }.also { if (!it) closeManagedBridge(managed) }
            }
            if (!accepted) return@launch

            managed.stdoutJob = hostScope.launch {
                pumpStdout(managed)
            }
            managed.stderrJob = hostScope.launch {
                drainStderr(managed)
            }
            managed.exitJob = hostScope.launch {
                val exitCode = runCatching { processSession.exitCode.await() }.getOrNull()
                managed.stdoutJob?.join()
                val removed = mutex.withLock {
                    if (bridges[frame.bridgeId] === managed) {
                        bridges.remove(frame.bridgeId)
                        true
                    } else {
                        false
                    }
                }
                if (removed) {
                    pushState(binding, frame.bridgeId, AcpBridgeState.Exited(exitCode, "ACP client exited"))
                }
            }

            pushState(binding, frame.bridgeId, AcpBridgeState.Ready)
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
            } catch (ex: Exception) {
                AcpHostLogger.warn(ex) { "Invalid base64 AcpStreamChunk for bridge '${frame.bridgeId}'" }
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
                    AcpHostLogger.warn(ex) { "Failed writing AcpStreamChunk to bridge '${frame.bridgeId}'" }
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
            hostScope.cancel()
            runCatching { processClient.close() }
        }
    }

    private suspend fun pumpStdout(managed: ManagedBridge) {
        val buffer = Buffer()
        try {
            while (true) {
                val read = managed.session.stdout.readAtMostTo(buffer, AcpStreamChunkMaxBytes.toLong())
                if (read == -1L) break
                if (read <= 0L) continue
                val bytes = buffer.readByteArray()
                val binding = mutex.withLock { activeSession?.takeIf { bridges[managed.bridgeId] === managed } } ?: continue
                runCatching {
                    binding.sendFrame(
                        EnvironmentControlFrame.AcpStreamChunk(
                            generation = binding.generation,
                            bridgeId = managed.bridgeId,
                            dataBase64 = Base64.encode(bytes),
                        ),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            AcpHostLogger.debug(ex) { "ACP stdout pump ended for bridge '${managed.bridgeId}'" }
        }
    }

    private suspend fun drainStderr(managed: ManagedBridge) {
        val buffer = Buffer()
        try {
            while (true) {
                val read = managed.session.stderr.readAtMostTo(buffer, 8192L)
                if (read == -1L) break
                buffer.clear()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort stderr drain.
        }
    }

    private suspend fun pushState(
        binding: SessionBinding,
        bridgeId: String,
        state: AcpBridgeState,
    ) {
        runCatching {
            binding.sendFrame(
                EnvironmentControlFrame.AcpBridgeStatePush(
                    generation = binding.generation,
                    bridgeId = bridgeId,
                    state = state,
                ),
            )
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
            managed.exitJob?.cancel()
            runCatching { managed.session.closeAndJoin() }
            managed.stdoutJob?.cancel()
            managed.stderrJob?.cancel()
        }
    }
}
