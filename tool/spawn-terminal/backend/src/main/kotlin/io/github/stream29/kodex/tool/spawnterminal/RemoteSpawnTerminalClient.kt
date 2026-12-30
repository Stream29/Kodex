package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.shell.ShellRejected
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.terminal.*
import io.github.stream29.kodex.utils.shellclient.LoweredShellLaunch
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

public sealed interface BoundTerminalState {
    public data class Running(public val ticket: String) : BoundTerminalState
    public data class Exited(public val exit: DynamicEventBody.ScriptRunExited) : BoundTerminalState
    public data object TerminatedPendingAck : BoundTerminalState
    public data object Frozen : BoundTerminalState
    public data object ForeignTicket : BoundTerminalState
}

public class TerminalRecovery(
    internal val adjudicate: suspend (ScriptRunRef, String) -> BoundTerminalState,
    internal val root: suspend (AgentId) -> AgentId?,
)

private data class PreparedTerminalLaunch(
    val environmentId: EnvironmentId,
    val gateway: EnvironmentFileSystem,
    val cwd: String,
    val launch: LoweredShellLaunch,
)

private data class TerminalOutputRead(
    val summary: EnvironmentTerminalSummary,
    val content: SpawnTerminalSliceProjection?,
    val outputIssue: TerminalOutputIssue?,
)

private val remoteToolLogger = io.github.oshai.kotlinlogging.KotlinLogging.logger {}

public class RemoteSpawnTerminalClient(
    private val targetProvider: suspend () -> Pair<RemoteWorkspaceTarget, TerminalShellPort?>,
    private val terminalStoreProvider: () -> TerminalStore?,
    private val clock: Clock = Clock.System,
    private val recoveryProvider: () -> TerminalRecovery? = { null },
) : BoundTerminalObservingClient {
    override val activeSessions: StateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>> =
        MutableStateFlow<Map<ScriptRunRef, SpawnTerminalProcessSession>>(emptyMap()).asStateFlow()

    private fun terminalStore(): TerminalStore =
        terminalStoreProvider() ?: throw SpawnTerminalToolException("Terminal storage is unavailable.")

    override suspend fun currentClockNow(): Instant? = terminalStoreProvider()?.currentTime()

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): SpawnTerminalStart = spawnTerminal(arguments, terminalId, dispatchTicket, null)

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        prepareDeadline: Instant?,
    ): SpawnTerminalStart {
        val store = terminalStore()
        val recovery = recoveryProvider()
        val deadlineMs = prepareDeadline?.toEpochMilliseconds()
        suspend fun freeze() = ScriptRunService.freezeUnclaimed(store, terminalId, dispatchTicket)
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

    override suspend fun observeBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalObservation = observeBoundTerminal(arguments, terminalId, dispatchTicket, null)

    override suspend fun observeBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        observationDeadline: TimeMark?,
    ): BoundTerminalObservation {
        val recovery = recoveryProvider() ?: return BoundTerminalRecoveryResult.Unavailable(
            "Terminal recovery storage is unavailable for ${terminalId.value}; retaining pending binding.",
        )
        return observeBoundTerminalWith(recovery, arguments, terminalId, dispatchTicket, observationDeadline)
    }

    override suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
    ): BoundTerminalRecoveryResult = recoverBoundTerminal(arguments, terminalId, dispatchTicket, null)

    override suspend fun recoverBoundTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        observationDeadline: TimeMark?,
    ): BoundTerminalRecoveryResult {
        val recovery = recoveryProvider() ?: return BoundTerminalRecoveryResult.Unavailable(
            "Terminal recovery storage is unavailable for ${terminalId.value}; retaining pending binding.",
        )
        val recoveryStart = clock.now()
        return when (val observation = observeBoundTerminalWith(recovery, arguments, terminalId, dispatchTicket, observationDeadline)) {
            is DeferredBoundTerminalExit -> {
                val elapsed = (clock.now() - recoveryStart).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0
                BoundTerminalRecoveryResult.Exited(observation.build(elapsed))
            }
            is BoundTerminalRecoveryResult -> observation
        }
    }

    private suspend fun observeBoundTerminalWith(
        recovery: TerminalRecovery,
        arguments: SpawnTerminalArguments,
        terminalId: ScriptRunRef,
        dispatchTicket: String,
        observationDeadline: TimeMark?,
    ): BoundTerminalObservation {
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
                    StableScriptRunExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                    StableScriptRunExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                    StableScriptRunExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                }
                val (read, fallbackIssue) = when {
                    exit.status == StableScriptRunExitedEvent.Status.Disconnected -> null to TerminalOutputIssue.Lost
                    arguments.timeout == 0L -> null to TerminalOutputIssue.Unsampled
                    else -> try {
                        if (observationDeadline == null) {
                            readTerminalOutput(terminalId, arguments.maxOutputTokens) to TerminalOutputIssue.Lost
                        } else {
                            val remainingMs = observationDeadline.remainingTerminalObservationMillis
                            val sampled = if (remainingMs > 0L) {
                                withTimeoutOrNull(remainingMs) {
                                    readTerminalOutput(terminalId, arguments.maxOutputTokens) to TerminalOutputIssue.Lost
                                }
                            } else {
                                null
                            }
                            if (sampled != null) {
                                sampled
                            } else {
                                currentCoroutineContext().ensureActive()
                                null to TerminalOutputIssue.Unavailable
                            }
                        }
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
                deferredBoundExit(
                    terminalId = terminalId,
                    status = exitStatus,
                    exitCode = if (exit.status == StableScriptRunExitedEvent.Status.Disconnected) null else exit.exitCode,
                    originalTokenCount = read?.content?.originalTokenCount ?: 0L,
                    output = read?.content?.text.orEmpty(),
                    shell = read?.summary?.shell ?: arguments.shell,
                    outputIssue = if (read == null) fallbackIssue else read.outputIssue,
                )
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
                        deferredBoundExit(
                            terminalId = terminalId,
                            status = lifecycle.toExecutionStatus(),
                            exitCode = (lifecycle as? TerminalLifecycle.Exited)?.exitCode,
                            originalTokenCount = 0L,
                            output = "",
                            shell = record.summary.shell ?: arguments.shell,
                            outputIssue = TerminalOutputIssue.Unsampled,
                        )
                    } else {
                        BoundTerminalRecoveryResult.Unavailable(
                            "Terminal ${terminalId.value} terminated pending exit event delivery; retaining pending binding.",
                        )
                    }
                }
            }
            BoundTerminalState.Frozen -> BoundTerminalRecoveryResult.UnknownOutcome(
                "Terminal ${terminalId.value} dispatch ticket is frozen; this check did not establish whether the command ran. The command was not re-dispatched.",
            )
            BoundTerminalState.ForeignTicket -> BoundTerminalRecoveryResult.UnknownOutcome(
                "Terminal ${terminalId.value} dispatch ticket mismatch; the command was not re-dispatched and existing state was not modified.",
            )
        }
    }

    private suspend fun readTerminalOutput(
        terminalId: ScriptRunRef,
        maxOutputTokens: Long,
    ): TerminalOutputRead? {
        val store = terminalStore()
        val read = try {
            store.readOutput(terminalId, 0uL, UInt.MAX_VALUE)
        } catch (rejected: TerminalRejected) {
            if (rejected is TerminalRejected.Local && rejected.reason == TerminalReason.SHELL_NOT_REGISTERED) {
                return null
            }
            val record = store.getRecord(terminalId) ?: return null
            return TerminalOutputRead(record.summary, content = null, outputIssue = rejected.toOutputIssue())
        }
        return when (read) {
            TerminalReadResult.NotFound -> null
            TerminalReadResult.NotRetained -> {
                val record = store.getRecord(terminalId) ?: return null
                TerminalOutputRead(record.summary, content = null, outputIssue = TerminalOutputIssue.Lost)
            }
            is TerminalReadResult.OffsetOutOfRange -> {
                val record = store.getRecord(terminalId) ?: return null
                TerminalOutputRead(record.summary, content = null, outputIssue = TerminalOutputIssue.Unavailable)
            }
            is TerminalReadResult.Chunk -> {
                TerminalOutputRead(
                    summary = read.record.summary,
                    content = read.slice.projectSpawnTerminalOutputToTokenBudget(maxOutputTokens),
                    outputIssue = if (read.incomplete) TerminalOutputIssue.Incomplete else null,
                )
            }
        }
    }

    override suspend fun snapshotTerminal(
        terminalId: ScriptRunRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? {
        val read = readTerminalOutput(terminalId, maxOutputTokens) ?: return null
        val summary = read.summary
        val status = summary.lifecycle.toExecutionStatus()
        val content = read.content
        return SpawnTerminalOutput(
            chunkId = nextRemoteChunkId(),
            wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
            exitCode = (summary.lifecycle as? TerminalLifecycle.Exited)?.exitCode,
            originalTokenCount = content?.originalTokenCount ?: 0L,
            output = content?.text.orEmpty(),
            terminalId = terminalId,
            status = status,
            timedOut = timedOut && status == TerminalExecutionStatus.Running,
            shell = summary.shell,
            exitedEventId = DynamicEventId.Exited(terminalId).encode(),
            outputIssue = read.outputIssue,
        )
    }

    override suspend fun disableExitNotification(terminalId: ScriptRunRef) {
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

private fun deferredBoundExit(
    terminalId: ScriptRunRef,
    status: TerminalExecutionStatus,
    exitCode: Int?,
    originalTokenCount: Long,
    output: String,
    shell: String?,
    outputIssue: TerminalOutputIssue?,
): DeferredBoundTerminalExit {
    check(status != TerminalExecutionStatus.Running) {
        "Deferred bound terminal exit requires a non-running status for ${terminalId.value}."
    }
    val chunkId = nextRemoteChunkId()
    val exitedEventId = DynamicEventId.Exited(terminalId).encode()
    return DeferredBoundTerminalExit { wallTimeSeconds ->
        SpawnTerminalOutput(
            chunkId = chunkId,
            wallTimeSeconds = wallTimeSeconds,
            exitCode = exitCode,
            originalTokenCount = originalTokenCount,
            output = output,
            terminalId = terminalId,
            status = status,
            timedOut = false,
            shell = shell,
            exitedEventId = exitedEventId,
            outputIssue = outputIssue,
        )
    }
}

private fun nextRemoteChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
