package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.*
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.*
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
    public data class Preparing(public val ticket: String, public val deadline: Instant?) : BoundTerminalState
    public data class Running(public val ticket: String) : BoundTerminalState
    public data class Exited(public val exit: DynamicEventBody.TerminalExited) : BoundTerminalState
    public data object Retired : BoundTerminalState
}

public class TerminalRecovery(
    internal val events: TerminalEventPort,
    internal val state: suspend (EnvironmentTerminalRef) -> BoundTerminalState?,
    internal val root: suspend (AgentId) -> AgentId?,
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
        val events = recovery?.events
        val deadlineMs = prepareDeadline?.toEpochMilliseconds() ?: when (val state = recovery?.state?.invoke(terminalId)) {
            null -> null // Standalone clients have no PG preparation row.
            is BoundTerminalState.Preparing -> state.deadline?.takeIf { state.ticket == dispatchTicket }
                ?.toEpochMilliseconds() ?: throw SpawnTerminalToolException("Invalid preparing ticket for ${terminalId.value}.")
            else -> throw SpawnTerminalToolException("Terminal ${terminalId.value} is no longer preparing.")
        }
        suspend fun freeze(reason: String) = TerminalService.freezeUnclaimed(store, events, terminalId, dispatchTicket, reason)
        val (target, shells) = targetProvider()
        val (environmentId, baseWorkdir, targetGateway) = target
        val gateway = targetGateway ?: run {
            freeze("TERMINAL_ENVIRONMENT_OFFLINE")
            throw SpawnTerminalToolException(offlineGatewayFailureMessage(environmentId))
        }
        val cwd = resolveRemoteSubpath(baseWorkdir, arguments.workdir)
        val launch = try {
            checkNotNull(shells).lowerLaunch(environmentId, arguments.shell, arguments.cmd)
        } catch (rejected: BusinessRejected) {
            freeze("TERMINAL_SHELL_INVALID")
            throw SpawnTerminalToolException(
                rejected.message ?: "Shell '${arguments.shell.orEmpty()}' is not registered on '${environmentId.value}'.",
                rejected,
            )
        }
        val startedAt = clock.now()
        val root = gateway.agentId?.let { owner -> runCatching { recovery?.root?.invoke(owner) }.getOrNull() }
        var stage = "reserved"
        val claimed = try {
            TerminalService.reserveAndClaim(store, events, terminalId, dispatchTicket, deadlineMs) {
                store.reserveTerminalTicket(
                    terminalId, dispatchTicket, environmentId, gateway.agentId, root,
                    arguments.notifyOnExit, arguments.name, arguments.cmd, cwd, launch.displayShellName,
                    prepareDeadlineEpochMs = deadlineMs,
                ).also { stage = "claimed" }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw SpawnTerminalToolException(
                failure.message ?: "Terminal dispatch ticket for ${terminalId.value} could not be $stage.", failure,
            )
        }
        if (claimed == null) throw SpawnTerminalToolException(
            "Terminal dispatch ticket for ${terminalId.value} expired or was frozen before dispatch.",
        )
        val result = gateway.spawnTerminal(
            EnvironmentOperation.SpawnTerminal(
                terminalId = terminalId,
                command = launch.command,
                workingDirectory = cwd,
                shellSpec = launch.directShell,
                env = launch.extraEnv,
                login = true,
                tty = true,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            if (result.state !is RemoteCallState.FailedDisconnectedUnknownOutcome) {
                withContext(NonCancellable) {
                    store.rollbackSpawn(terminalId, environmentId, gateway.agentId, dispatchTicket)
                    if (events != null) {
                        runCatching { events.retire(terminalId, dispatchTicket, "TERMINAL_SPAWN_FAILED") }
                    }
                }
            }
            throw SpawnTerminalToolException(result.agentFacingMessage)
        }
        if (events != null) {
            withContext(NonCancellable) {
                runCatching { events.confirm(terminalId, dispatchTicket) }
                    .onFailure { failure ->
                        remoteToolLogger.warn(failure) {
                            "Failed to confirm terminal ${terminalId.value} started in the event ledger; exit bridge remains authoritative."
                        }
                    }
            }
        }
        val exitedEventId = DynamicEventId.Exited(terminalId).encode()
        val immediate = if (arguments.timeout == 0L) {
            snapshotTerminal(terminalId, arguments.maxOutputTokens, startedAt, timedOut = false)
                ?: SpawnTerminalOutput(
                    chunkId = nextRemoteChunkId(),
                    wallTimeSeconds = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0,
                    exitCode = null,
                    originalTokenCount = 0L,
                    output = "",
                    terminalId = terminalId,
                    status = TerminalExecutionStatus.Running,
                    shell = launch.displayShellName,
                    exitedEventId = exitedEventId,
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
        val unknown = BoundTerminalRecoveryResult.UnknownOutcome(
            "Unknown outcome for bound terminal ${terminalId.value}; the command was not re-dispatched.",
        )
        val recovery = recoveryProvider() ?: return unknown
        return when (val state = recovery.state(terminalId)) {
            is BoundTerminalState.Exited -> {
                val exit = state.exit
                val snapshot = try {
                    snapshotTerminal(terminalId, arguments.maxOutputTokens, clock.now(), timedOut = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    remoteToolLogger.warn(failure) { "Retained output unavailable for ${terminalId.value}." }
                    null
                }
                val output = SpawnTerminalOutput(
                    chunkId = snapshot?.chunkId ?: nextRemoteChunkId(),
                    wallTimeSeconds = snapshot?.wallTimeSeconds ?: 0.0,
                    originalTokenCount = snapshot?.originalTokenCount ?: 0L,
                    output = snapshot?.output.orEmpty(),
                    terminalId = terminalId,
                    shell = snapshot?.shell ?: arguments.shell,
                    status = when (exit.status) {
                        StableTerminalExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                        StableTerminalExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                        StableTerminalExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                    },
                    exitCode = exit.exitCode,
                    exitedEventId = DynamicEventId.Exited(terminalId).encode(),
                )
                BoundTerminalRecoveryResult.Exited(output)
            }
            is BoundTerminalState.Running ->
                if (state.ticket == dispatchTicket) BoundTerminalRecoveryResult.Running else unknown
            is BoundTerminalState.Preparing -> {
                if (state.ticket == dispatchTicket &&
                    terminalStore().freezePreparingTicket(terminalId, dispatchTicket)
                ) {
                    recovery.events.retire(terminalId, dispatchTicket, "TERMINAL_RECOVERY_UNCLAIMED")
                }
                unknown
            }
            BoundTerminalState.Retired, null -> unknown
        }
    }

    override suspend fun snapshotTerminal(
        terminalId: EnvironmentTerminalRef,
        maxOutputTokens: Long,
        startedAt: Instant,
        timedOut: Boolean,
    ): SpawnTerminalOutput? {
        val store = terminalStore()
        val (record, slice) = store.readOutput(terminalId, 0uL, UInt.MAX_VALUE) as? TerminalReadResult.Chunk ?: return null
        val summary = record.summary
        val formatted = slice.renderedBytes().decodeToString().truncateSpawnTerminalOutputToTokenBudget(maxOutputTokens)
        val status = when (summary.lifecycle) {
            TerminalLifecycle.Running -> TerminalExecutionStatus.Running
            is TerminalLifecycle.Exited -> TerminalExecutionStatus.Exited
            TerminalLifecycle.Killed -> TerminalExecutionStatus.Killed
        }
        return SpawnTerminalOutput(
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
        )
    }

    override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) {
        terminalStore().disableExitNotification(terminalId)
    }

    override fun close(): Unit = Unit
}

private fun nextRemoteChunkId(): String = buildString(6) {
    repeat(6) { append(Random.nextInt(16).toString(16)) }
}
