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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
private const val AcpDisconnectRetentionMillis: Long = 120_000L

internal fun defaultAgyAcpProcessCommand(): ProcessCommand = ProcessCommand(
    executable = "agy",
    arguments = listOf("acp", "--process-per-session", "--dangerously-skip-permissions"),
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
    private val disconnectRetentionMillis: Long = AcpDisconnectRetentionMillis,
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
    private var activeSession: SessionBinding? = null
    private var disconnectReapJob: Job? = null

    suspend fun attachSession(
        generation: ConnectionGeneration,
        sendFrame: suspend (EnvironmentControlFrame) -> Unit,
    ) {
        mutex.withLock {
            disconnectReapJob?.cancel()
            disconnectReapJob = null
            activeSession = SessionBinding(generation, sendFrame)
        }
    }

    suspend fun detachSession(generation: ConnectionGeneration) {
        mutex.withLock {
            if (activeSession?.generation != generation) return
            activeSession = null
            if (bridges.isNotEmpty() && disconnectRetentionMillis > 0L) {
                disconnectReapJob?.cancel()
                disconnectReapJob = hostScope.launch {
                    delay(disconnectRetentionMillis)
                    closeAllBridges()
                }
            } else if (bridges.isNotEmpty()) {
                hostScope.launch { closeAllBridges() }
            }
        }
    }

    fun handleOpen(frame: EnvironmentControlFrame.AcpBridgeOpen) {
        hostScope.launch {
            val binding = mutex.withLock { activeSession } ?: return@launch
            if (binding.generation != frame.generation) return@launch

            val existing = mutex.withLock { bridges[frame.bridgeId] }
            if (existing != null) {
                pushState(binding, frame.bridgeId, AcpBridgeState.Ready)
                return@launch
            }

            val processSession = try {
                val command = frame.command?.takeIf { it.isNotBlank() }
                    ?.let { ProcessCommand(executable = it, arguments = frame.args) }
                    ?: commandFactory()
                processClient.start(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                AcpHostLogger.warn(ex) { "Failed to start ACP bridge '${frame.bridgeId}'" }
                pushState(
                    binding = binding,
                    bridgeId = frame.bridgeId,
                    state = AcpBridgeState.Exited(exitCode = null, message = ex.message ?: "Failed to start ACP client"),
                )
                return@launch
            }

            val managed = ManagedBridge(frame.bridgeId, processSession)
            val replaced = mutex.withLock {
                val prior = bridges[frame.bridgeId]
                if (prior != null) {
                    true
                } else {
                    bridges[frame.bridgeId] = managed
                    false
                }
            }
            if (replaced) {
                runCatching { processSession.closeAndJoin() }
                pushState(binding, frame.bridgeId, AcpBridgeState.Ready)
                return@launch
            }

            managed.stdoutJob = hostScope.launch {
                pumpStdout(managed)
            }
            managed.stderrJob = hostScope.launch {
                drainStderr(managed)
            }
            managed.exitJob = hostScope.launch {
                val exitCode = runCatching { processSession.exitCode.await() }.getOrNull()
                val removed = mutex.withLock {
                    if (bridges[frame.bridgeId] === managed) {
                        bridges.remove(frame.bridgeId)
                        true
                    } else {
                        false
                    }
                }
                managed.stdoutJob?.join()
                if (removed) {
                    val currentBinding = mutex.withLock { activeSession }
                    if (currentBinding != null) {
                        pushState(
                            binding = currentBinding,
                            bridgeId = frame.bridgeId,
                            state = AcpBridgeState.Exited(exitCode = exitCode, message = "ACP client exited"),
                        )
                    }
                }
            }

            pushState(binding, frame.bridgeId, AcpBridgeState.Ready)
        }
    }

    fun handleChunk(frame: EnvironmentControlFrame.AcpStreamChunk) {
        hostScope.launch {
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

    fun handleClose(frame: EnvironmentControlFrame.AcpBridgeClose) {
        hostScope.launch {
            val managed = mutex.withLock {
                val binding = activeSession
                if (binding != null && binding.generation != frame.generation) return@withLock null
                bridges.remove(frame.bridgeId)
            } ?: return@launch
            closeManagedBridge(managed)
        }
    }

    suspend fun shutdownAndJoin() {
        withContext(NonCancellable) {
            mutex.withLock {
                disconnectReapJob?.cancel()
                disconnectReapJob = null
                activeSession = null
            }
            closeAllBridges()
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
                val binding = mutex.withLock { activeSession } ?: continue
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

    private suspend fun closeAllBridges() {
        val toClose = mutex.withLock {
            val copy = bridges.values.toList()
            bridges.clear()
            copy
        }
        for (managed in toClose) {
            closeManagedBridge(managed)
        }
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
