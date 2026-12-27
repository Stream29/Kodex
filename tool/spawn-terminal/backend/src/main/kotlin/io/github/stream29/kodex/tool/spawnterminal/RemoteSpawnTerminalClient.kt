package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.utils.shellclient.LoweredShellLaunch
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

public sealed interface BoundTerminalState {
    public data class Running(public val ticket: String) : BoundTerminalState
    public data class Exited(public val exit: DynamicEventBody.TerminalExited) : BoundTerminalState
    public data object TerminatedPendingAck : BoundTerminalState
    public data object Frozen : BoundTerminalState
    public data object ForeignTicket : BoundTerminalState
}

public class TerminalRecovery(
    internal val adjudicate: suspend (EnvironmentTerminalRef, String) -> BoundTerminalState,
    internal val root: suspend (AgentId) -> AgentId?,
)

private data class PreparedTerminalLaunch(
    val environmentId: EnvironmentId,
    val gateway: EnvironmentFileSystem,
    val cwd: String,
    val launch: LoweredShellLaunch,
)

private val remoteToolLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger {}

public class RemoteSpawnTerminalClient(
    private val targetProvider: suspend () -> Pair<RemoteWorkspaceTarget, TerminalShellPort?>,
    private val terminalStoreProvider: () -> TerminalStore?,
    private val clock: Clock = Clock.System,
    private val recoveryProvider: () -> TerminalRecovery? = { null },
) : SpawnTerminalClient {
    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> =
        MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap()).asStateFlow()

    private fun terminalStore(): TerminalStore =
        terminalStoreProvider() ?: throw SpawnTerminalToolException("Terminal storage is unavailable.")

    override suspend fun currentClockNow(): Instant? = terminalStoreProvider()?.currentTime()

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart = spawnTerminal(arguments, terminalId, dispatchTicket, null)

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart {
        val store = terminalStore()
        val recovery = recoveryProvider()
        val deadlineMs = prepareDeadline?.toEpochMilliseconds()
        suspend fun freeze() = TerminalService.freezeUnclaimed(store, terminalId, dispatchTicket)
        val (environmentId, gateway, cwd, launch) = try {
            val (target, shells) = targetProvider()
            val (resolvedEnvironmentId, baseWorkdir, targetGateway) = target
            val resolvedGateway = targetGateway
                ?: throw SpawnTerminalToolException(offlineGatewayFailureMessage(resolvedEnvironmentId) + " (Display name unavailable.)")
            val resolvedCwd = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
            val resolvedLaunch = try {
                checkNotNull(shells).lowerLaunch(resolvedEnvironmentId, arguments.shell, arguments.cmd)
            } catch (rejected: ShellRejected) {
                throw SpawnTerminalToolException(
                    rejected.message ?: "Shell '${arguments.shell.orEmpty()}' is not registered on '${resolvedEnvironmentId.value}'.",
                    rejected,
                )
            }
            PreparedTerminalLaunch(resolvedEnvironmentId, resolvedGateway, resolvedCwd, resolvedLaunch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            freeze()
            if (failure is SpawnTerminalToolException) throw failure
            throw SpawnTerminalToolException(
                failure.message ?: "Failed to prepare terminal dispatch for ${terminalId.value}.",
                failure,
            )
        }
        val startedAt = clock.now()
        val root = gateway.agentId?.let { owner -> runCatching { recovery?.root?.invoke(owner) }.getOrNull() }
        val claimed = try {
            store.claimDispatchTicket(
                ref = terminalId,
                dispatchTicket = dispatchTicket,
                environmentId = environmentId,
                agentId = gateway.agentId,
                rootAgentId = root,
                notifyOnExit = arguments.notifyOnExit,
                name = arguments.name,
                command = arguments.cmd,
                cwd = cwd,
                shell = launch.displayShellName,
                prepareDeadlineEpochMs = deadlineMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            freeze()
            throw SpawnTerminalToolException(
                failure.message ?: "Terminal dispatch ticket for ${terminalId.value} could not be claimed.",
                failure,
            )
        }
        if (claimed == null) throw SpawnTerminalToolException(
            "Terminal dispatch ticket for ${terminalId.value} expired or was frozen before dispatch.",
        )
        val result = gateway.spawnTerminal(
            EnvironmentOperation.SpawnTerminal(
                terminalId = terminalId,
                dispatchTicket = dispatchTicket,
                command = launch.command,
                workingDirectory = cwd,
                shellSpec = launch.directShell,
                env = launch.extraEnv,
                login = true,
                tty = true,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            if (!result.state.sideEffectsPossible) {
                withContext(NonCancellable) {
                    store.rollbackSpawn(terminalId, environmentId, gateway.agentId, dispatchTicket)
                }
            }
            throw SpawnTerminalToolException(result.workspaceToolMessage(gateway.hub))
        }
        val exitedEventId = DynamicEventId.Exited(terminalId).encode()
        val immediate = if (arguments.timeout == 0L) {
            SpawnTerminalOutput(
                chunkId = nextRemoteChunkId(),
                wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                exitCode = null,
                originalTokenCount = 0L,
                output = "",
                terminalId = terminalId,
                status = TerminalExecutionStatus.Running,
                shell = launch.displayShellName,
                exitedEventId = exitedEventId,
                outputIssue = TerminalOutputIssue.Unsampled,
            )
        } else {
            null
        }
        return SpawnTerminalStart(terminalId, immediate)
    }

    override suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult {
        val recovery = recoveryProvider() ?: return BoundTerminalRecoveryResult.Unavailable(
            "Terminal recovery storage is unavailable for ${terminalId.value}; retaining pending binding.",
        )
        val recoveryStart = clock.now()
        val state = try {
            recovery.adjudicate(terminalId, dispatchTicket)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            remoteToolLogger.warn(failure) { "Failed to adjudicate bound terminal ${terminalId.value}." }
            return BoundTerminalRecoveryResult.Unavailable(
                "Terminal recovery adjudication failed for ${terminalId.value}; retaining pending binding.",
            )
        }
        return when (state) {
            is BoundTerminalState.Exited -> {
                val exit = state.exit
                val exitStatus = when (exit.status) {
                    StableTerminalExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                    StableTerminalExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                    StableTerminalExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                }
                val (snapshot, fallbackIssue) = when {
                    exit.status == StableTerminalExitedEvent.Status.Disconnected -> null to TerminalOutputIssue.Lost
                    arguments.timeout == 0L -> null to TerminalOutputIssue.Unsampled
                    else -> try {
                        snapshotTerminal(terminalId, arguments.maxOutputTokens, recoveryStart, timedOut = false) to
                            TerminalOutputIssue.Lost
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (rejected: TerminalRejected) {
                        remoteToolLogger.warn(rejected) { "Retained output unavailable for ${terminalId.value}." }
                        null to rejected.toOutputIssue()
                    } catch (failure: Exception) {
                        remoteToolLogger.warn(failure) { "Retained output unavailable for ${terminalId.value}." }
                        null to TerminalOutputIssue.Unavailable
                    }
                }
                val output = SpawnTerminalOutput(
                    chunkId = snapshot?.chunkId ?: nextRemoteChunkId(),
                    wallTimeSeconds = (clock.now() - recoveryStart).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                    originalTokenCount = snapshot?.originalTokenCount ?: 0L,
                    output = snapshot?.output.orEmpty(),
                    terminalId = terminalId,
                    shell = snapshot?.shell ?: arguments.shell,
                    status = exitStatus,
                    exitCode = if (exit.status == StableTerminalExitedEvent.Status.Disconnected) null else exit.exitCode,
                    exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                    outputIssue = snapshot?.outputIssue ?: if (snapshot == null) fallbackIssue else null,
                )
                BoundTerminalRecoveryResult.Exited(output)
            }
            is BoundTerminalState.Running ->
                if (state.ticket == dispatchTicket) {
                    BoundTerminalRecoveryResult.Running
                } else {
                    BoundTerminalRecoveryResult.UnknownOutcome(
                        "Terminal ${terminalId.value} dispatch ticket mismatch; the command was not re-dispatched and existing state was not modified.",
                    )
                }
            BoundTerminalState.TerminatedPendingAck -> {
                if (arguments.timeout > 0L) {
                    BoundTerminalRecoveryResult.Running
                } else {
                    val record = try {
                        terminalStore().getRecord(terminalId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        remoteToolLogger.warn(failure) {
                            "Failed to read metadata record for terminated-pending-ack terminal ${terminalId.value}."
                        }
                        return BoundTerminalRecoveryResult.Unavailable(
                            "Terminal ${terminalId.value} terminated pending exit event delivery and metadata is unavailable; retaining pending binding.",
                        )
                    }
                    val lifecycle = record?.summary?.lifecycle
                    if (record != null && lifecycle != null && lifecycle != TerminalLifecycle.Running) {
                        BoundTerminalRecoveryResult.Exited(
                            SpawnTerminalOutput(
                                chunkId = nextRemoteChunkId(),
                                wallTimeSeconds = (clock.now() - recoveryStart).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                                exitCode = (lifecycle as? TerminalLifecycle.Exited)?.exitCode,
                                originalTokenCount = 0L,
                                output = "",
                                terminalId = terminalId,
                                status = lifecycle.toExecutionStatus(),
                                shell = record.summary.shell ?: arguments.shell,
                                exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                                outputIssue = TerminalOutputIssue.Unsampled,
                            ),
                        )
                    } else {
                        BoundTerminalRecoveryResult.Unavailable(
                            "Terminal ${terminalId.value} terminated pending exit event delivery; retaining pending binding.",
                        )
                    }
                }
            }
            BoundTerminalState.Frozen -> BoundTerminalRecoveryResult.UnknownOutcome(
                "Terminal ${terminalId.value} was frozen before dispatch; the command was not re-dispatched.",
            )
            BoundTerminalState.ForeignTicket -> BoundTerminalRecoveryResult.UnknownOutcome(
                "Terminal ${terminalId.value} dispatch ticket mismatch; the command was not re-dispatched and existing state was not modified.",
            )
        }
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? {
        val store = terminalStore()
        fun fallbackOutput(record: TerminalRecord, issue: TerminalOutputIssue): SpawnTerminalOutput {
            val summary = record.summary
            val status = summary.lifecycle.toExecutionStatus()
            return SpawnTerminalOutput(
                chunkId = nextRemoteChunkId(),
                wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                exitCode = (summary.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
                originalTokenCount = 0L,
                output = "",
                terminalId = terminalId,
                status = status,
                timedOut = timedOut && status == TerminalExecutionStatus.Running,
                shell = summary.shell,
                exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                outputIssue = issue,
            )
        }
        val read = try {
            store.readOutput(terminalId, 0uL, UInt.MAX_VALUE)
        } catch (rejected: TerminalRejected) {
            if (rejected is TerminalRejected.Local && rejected.reason == TerminalReason.SHELL_NOT_REGISTERED) {
                return null
            }
            val record = store.getRecord(terminalId) ?: return null
            return fallbackOutput(record, rejected.toOutputIssue())
        }
        return when (read) {
            TerminalReadResult.NotFound -> null
            TerminalReadResult.NotRetained -> {
                val record = store.getRecord(terminalId) ?: return null
                fallbackOutput(record, TerminalOutputIssue.Lost)
            }
            is TerminalReadResult.OffsetOutOfRange -> {
                val record = store.getRecord(terminalId) ?: return null
                fallbackOutput(record, TerminalOutputIssue.Unavailable)
            }
            is TerminalReadResult.Chunk -> {
                val summary = read.record.summary
                val slice = read.slice
                val formatted = slice.renderedBytes().decodeToString().truncateSpawnTerminalOutputToTokenBudget(maxOutputTokens)
                val status = summary.lifecycle.toExecutionStatus()
                SpawnTerminalOutput(
                    chunkId = nextRemoteChunkId(),
                    wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                    exitCode = (summary.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
                    originalTokenCount = maxOf(formatted.originalTokenCount, ((slice.totalByteCount + 3uL) / 4uL).toLong()),
                    output = formatted.text,
                    terminalId = terminalId,
                    status = status,
                    timedOut = timedOut && status == TerminalExecutionStatus.Running,
                    shell = summary.shell,
                    exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                    outputIssue = if (read.incomplete) TerminalOutputIssue.Incomplete else null,
                )
            }
        }
    }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        terminalStore().disableExitNotification(terminalId)
    }

    override fun close(): Unit = Unit
}

private fun TerminalLifecycle.toExecutionStatus(): TerminalExecutionStatus = when (this) {
    TerminalLifecycle.Running -> TerminalExecutionStatus.Running
    is TerminalLifecycle.Exited -> TerminalExecutionStatus.Exited
    TerminalLifecycle.Killed -> TerminalExecutionStatus.Killed
}

private fun TerminalRejected.toOutputIssue(): TerminalOutputIssue = when (this) {
    is TerminalRejected.Local -> when (reason) {
        TerminalReason.OUTPUT_INCOMPLETE -> TerminalOutputIssue.Incomplete
        TerminalReason.OUTPUT_NOT_RETAINED,
        TerminalReason.SHELL_NOT_REGISTERED,
        -> TerminalOutputIssue.Lost
        TerminalReason.BUSY,
        TerminalReason.UNAVAILABLE,
        TerminalReason.OFFSET_OUT_OF_RANGE,
        TerminalReason.INVALID_REQUEST,
        TerminalReason.GENERATION_EXHAUSTED,
        TerminalReason.SHELL_STDIN_CLOSED,
        -> TerminalOutputIssue.Unavailable
    }
    is TerminalRejected.Remote,
    is TerminalRejected.Closed,
    -> TerminalOutputIssue.Unavailable
}

private fun nextRemoteChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
