package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val TerminalObservationBatchBudgetMillis: Long = 5_000L

internal class InvalidTerminalHistory(message: String) : IllegalStateException(message)

internal fun Exception.propagateRecoveryFence() {
    if (this is InvalidTerminalHistory || this is TurnInvalidException || this is TurnCancellingException ||
        this is StorageHandoff || isProviderWriteOwnershipLost()
    ) throw this
}

internal suspend inline fun <T> recoveryOperation(block: () -> T): T {
    val result = try {
        block()
    } catch (failure: Exception) {
        failure.propagateRecoveryFence()
        currentCoroutineContext().ensureActive()
        throw RecoverableTurnInterruptionException("Could not confirm turn state; retaining pending work.", failure)
    }
    recoveryProgress()
    return result
}

/** Only an adjacent unbound predecessor proves the start of a continuous binding segment. */
internal suspend fun KodexAgentStorage.bindingStarts(
    frontier: MainTrackFrontier,
    pending: List<PendingRecord>,
): Map<PendingSpawnTerminal, Instant> {
    val unresolved = pending.filterIsInstance<PendingSpawnTerminal>().filter { it.terminalId != null }.toMutableSet()
    val starts = mutableMapOf<PendingSpawnTerminal, Instant>()
    var upper = frontier.mainTrackIndex
    fun invalid(call: PendingSpawnTerminal, index: Long): Nothing = throw InvalidTerminalHistory(
        "Cannot prove first terminal binding for agent=$agentId frontier=$frontier call=${call.callId} " +
            "item=${call.itemId} terminal=${call.terminalId} at commit=$index.",
    )
    while (unresolved.isNotEmpty()) {
        if (upper < 1) invalid(unresolved.first(), upper)
        val page = recoveryOperation {
            getLastCommitsIn(1L..upper, setOf(CommitType.SnapshotPendingTools), 16, frontier.revertClock)
        }
        if (page.isEmpty()) invalid(unresolved.first(), upper)
        for (row in page.asReversed()) {
            val items = (row.commit as Snapshot.PendingTools).items
            val iterator = unresolved.iterator()
            while (iterator.hasNext()) {
                val call = iterator.next()
                val prior = items.singleOrNull { it is PendingToolCall && it.callId == call.callId }
                    as? PendingSpawnTerminal ?: invalid(call, row.commitIndex)
                if (prior.itemId != call.itemId) invalid(call, row.commitIndex)
                if (prior.terminalId == null) {
                    if (call !in starts) invalid(call, row.commitIndex)
                    iterator.remove()
                } else {
                    if (prior.terminalId != call.terminalId || prior.dispatchTicket != call.dispatchTicket ||
                        row.createdAt == Instant.DISTANT_PAST || row.createdAt == Instant.DISTANT_FUTURE
                    ) invalid(call, row.commitIndex)
                    starts[call] = row.createdAt
                }
            }
            if (unresolved.isEmpty()) return starts
        }
        upper = page.first().commitIndex - 1
    }
    return starts
}

internal fun EventOutcome?.terminalExit(): DynamicEventBody.ScriptRunExited? {
    if (this !is EventOutcome.Occurred) return null
    val body = try {
        decodeBody() as? DynamicEventBody.ScriptRunExited
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    return body.takeIf { eventId == DynamicEventId.Exited(it.terminalId).encode() }
}

internal fun RawControlsSnapshot.terminalExits(
    revertClock: RevertClock,
    inbound: EventOutcome.Occurred? = null,
): Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> = buildMap {
    for (entry in this@terminalExits.entries) {
        val steer = (entry as? QueuedControlEntry.Valid)?.control as? TurnControl.Steer ?: continue
        if (steer.targetRevertClock != null && steer.targetRevertClock != revertClock) continue
        val exit = steer.occurredEvent.terminalExit() ?: continue
        put(exit.terminalId, exit)
    }
    inbound.terminalExit()?.let { put(it.terminalId, it) }
}

internal val SpawnTerminalOutput?.isFinalExit: Boolean
    get() = this != null && status != null && status != TerminalExecutionStatus.Running

internal val BoundTerminalObservation?.isExited: Boolean
    get() = this is BoundTerminalRecoveryResult.Exited || this is DeferredBoundTerminalExit

internal data class TerminalObservation(
    val ref: ScriptRunRef,
    val startedAt: Instant,
    val arguments: SpawnTerminalArguments,
    val sample: Sample,
    val decision: BoundTerminalObservation? = null,
) {
    sealed interface Sample {
        data class Returned(val snapshot: SpawnTerminalOutput?) : Sample
        data class Failed(val error: Exception) : Sample
        data object BudgetExhausted : Sample
    }

    val snapshot: SpawnTerminalOutput?
        get() = (sample as? Sample.Returned)?.snapshot

    val error: Exception?
        get() = (sample as? Sample.Failed)?.error

    val hasRunningSample: Boolean
        get() {
            val current = snapshot ?: return false
            if (current.status != TerminalExecutionStatus.Running) return false
            return when (current.outputIssue) {
                null, TerminalOutputIssue.Incomplete -> true
                TerminalOutputIssue.Unavailable,
                TerminalOutputIssue.Lost,
                TerminalOutputIssue.Unsampled,
                -> false
            }
        }

    fun output(clock: Clock, exit: DynamicEventBody.ScriptRunExited?): StableSpawnTerminalResult.Output? {
        val elapsed = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0
        if (decision is DeferredBoundTerminalExit) {
            return StableSpawnTerminalResult.Output(decision.build(elapsed))
        }
        val currentSnapshot = snapshot
        val value = if (exit != null && exit.terminalId == ref) {
            val isDisconnected = exit.status == StableScriptRunExitedEvent.Status.Disconnected
            val resolvedIssue = when {
                isDisconnected -> if (currentSnapshot?.output.isNullOrEmpty()) TerminalOutputIssue.Lost else TerminalOutputIssue.Incomplete
                currentSnapshot == null -> when (sample) {
                    is Sample.Failed, Sample.BudgetExhausted -> TerminalOutputIssue.Unavailable
                    is Sample.Returned -> TerminalOutputIssue.Lost
                }
                hasRunningSample -> TerminalOutputIssue.Incomplete
                else -> currentSnapshot.outputIssue
            }
            SpawnTerminalOutput(
                chunkId = currentSnapshot?.chunkId ?: Random.nextInt(0x1000000).toString(16).padStart(6, '0'),
                wallTimeSeconds = elapsed,
                exitCode = if (isDisconnected) null else exit.exitCode,
                originalTokenCount = currentSnapshot?.originalTokenCount ?: 0L,
                output = currentSnapshot?.output.orEmpty(),
                terminalId = ref,
                shell = currentSnapshot?.shell ?: arguments.shell,
                status = when (exit.status) {
                    StableScriptRunExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                    StableScriptRunExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                    StableScriptRunExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                },
                timedOut = false,
                exitedEventId = DynamicEventId.Exited(ref).encode(),
                outputIssue = resolvedIssue,
            )
        } else currentSnapshot?.copy(
            wallTimeSeconds = elapsed,
            terminalId = ref,
            timedOut = currentSnapshot.timedOut && !currentSnapshot.isFinalExit,
            exitedEventId = DynamicEventId.Exited(ref).encode(),
        ) ?: return null
        return StableSpawnTerminalResult.Output(value)
    }

    fun awaitCommit(
        pending: PendingSpawnTerminalAwait,
        clock: Clock,
        exit: DynamicEventBody.ScriptRunExited?,
        timedOut: Boolean,
    ): StableSpawnTerminal {
        val result = output(clock, exit)
        val adjusted = when {
            result != null && result.value.status == TerminalExecutionStatus.Running && timedOut ->
                StableSpawnTerminalResult.Output(result.value.copy(timedOut = true))
            result != null -> result
            else -> when (sample) {
                is Sample.Failed -> StableSpawnTerminalResult.Failure(
                    "Failed to read output for run_id=${ref.value} (exited_event_id=${scriptRunExitedEventId(ref)}). " +
                        "Process state is unknown. The command was not re-dispatched.",
                )
                Sample.BudgetExhausted -> {
                    val exitedEventId = DynamicEventId.Exited(ref).encode()
                    StableSpawnTerminalResult.Failure(
                        "Wait for terminal ${ref.value} (exited_event_id=$exitedEventId) was registered, " +
                            "but the output sampling budget was exhausted. " +
                            "Execution status is unknown; the command was not re-dispatched.",
                    )
                }
                is Sample.Returned -> StableSpawnTerminalResult.Failure("Terminal ${ref.value} is no longer available.")
            }
        }
        return StableSpawnTerminal(pending.callId, pending.itemId, arguments, adjusted)
    }
}

internal suspend fun SpawnTerminalClient.observeTerminal(
    ref: ScriptRunRef,
    args: SpawnTerminalArguments,
    startedAt: Instant,
    timedOut: Boolean = false,
): TerminalObservation {
    val observation = try {
        val snapshot = snapshotTerminal(ref, args.maxOutputTokens, startedAt, timedOut)
        TerminalObservation(
            ref,
            startedAt,
            args,
            TerminalObservation.Sample.Returned(snapshot?.takeIf { it.terminalId == null || it.terminalId == ref }),
        )
    } catch (failure: Exception) {
        failure.propagateRecoveryFence()
        TerminalObservation(ref, startedAt, args, TerminalObservation.Sample.Failed(failure))
    }
    recoveryProgress()
    return observation
}

internal suspend fun SpawnTerminalClient.observeTerminalWithBudget(
    ref: ScriptRunRef,
    args: SpawnTerminalArguments,
    startedAt: Instant,
    batchDeadline: TimeMark,
    timedOut: Boolean = false,
): TerminalObservation {
    currentCoroutineContext().ensureActive()
    val remainingMs = batchDeadline.remainingTerminalObservationMillis
    val observed = if (remainingMs > 0L) {
        withTimeoutOrNull(remainingMs.milliseconds) {
            observeTerminal(ref, args, startedAt, timedOut)
        }
    } else {
        null
    }
    currentCoroutineContext().ensureActive()
    return observed ?: TerminalObservation(
        ref = ref,
        startedAt = startedAt,
        arguments = args,
        sample = TerminalObservation.Sample.BudgetExhausted,
    )
}

internal suspend fun SpawnTerminalClient.observeBinding(
    pending: PendingSpawnTerminal,
    startedAt: Instant,
    closing: Boolean,
    batchDeadline: TimeMark? = null,
): TerminalObservation {
    val ref = checkNotNull(pending.terminalId)
    val ticket = checkNotNull(pending.dispatchTicket)
    val args = pending.arguments
    val decision: BoundTerminalObservation = recoveryOperation {
        val result = if (this is BoundTerminalObservingClient) {
            observeBoundTerminal(args, ref, ticket, batchDeadline)
        } else {
            recoverBoundTerminal(args, ref, ticket, batchDeadline)
        }
        if (result is BoundTerminalRecoveryResult.Unavailable) throw RecoverableTurnInterruptionException(result.message)
        result
    }
    if (decision is DeferredBoundTerminalExit) {
        return TerminalObservation(ref, startedAt, args, TerminalObservation.Sample.Returned(null), decision = decision)
    }
    if (decision is BoundTerminalRecoveryResult.Exited) {
        return TerminalObservation(ref, startedAt, args, TerminalObservation.Sample.Returned(decision.output), decision = decision)
    }
    if (decision == BoundTerminalRecoveryResult.Running) {
        if (args.timeout == 0L) {
            val unsampled = SpawnTerminalOutput(
                chunkId = Random.nextInt(0x1000000).toString(16).padStart(6, '0'),
                wallTimeSeconds = 0.0,
                exitCode = null,
                originalTokenCount = 0L,
                output = "",
                terminalId = ref,
                status = TerminalExecutionStatus.Running,
                shell = args.shell,
                exitedEventId = DynamicEventId.Exited(ref).encode(),
                outputIssue = TerminalOutputIssue.Unsampled,
            )
            return TerminalObservation(ref, startedAt, args, TerminalObservation.Sample.Returned(unsampled), decision = decision)
        }
        if (closing) {
            val observation = if (batchDeadline != null) {
                observeTerminalWithBudget(ref, args, startedAt, batchDeadline)
            } else {
                observeTerminal(ref, args, startedAt)
            }
            return observation.copy(decision = decision)
        }
    }
    return TerminalObservation(ref, startedAt, args, TerminalObservation.Sample.Returned(null), decision = decision)
}

internal suspend fun recoverBoundPendingSpawnTerminal(
    host: TurnOwner.Settlement,
    pending: PendingSpawnTerminal,
    spawnTerminalClient: SpawnTerminalClient,
    clock: Clock,
    startedAt: Instant,
    frontier: MainTrackFrontier,
    complete: suspend (StableSpawnTerminalResult) -> Unit,
) {
    var observed = spawnTerminalClient.observeBinding(pending, startedAt, closing = false)
    val decision = observed.decision
    val args = pending.arguments
    val result = when {
        decision is BoundTerminalRecoveryResult.UnknownOutcome -> StableSpawnTerminalResult.Failure(decision.message)
        decision.isExited -> checkNotNull(observed.output(clock, null))
        else -> {
            val exit = recoveryOperation { host.terminalControls() }.terminalExits(frontier.revertClock)[observed.ref]
            if (args.timeout > 0L) {
                if (exit == null) {
                    host.confirmTerminalWrite(frontier, pending, null, startedAt) {
                        host.awaitTerminal(pending, startedAt)
                    }
                    return
                }
                observed = spawnTerminalClient.observeTerminal(observed.ref, args, startedAt)
            }
            observed.output(clock, exit) ?: observed.error?.let {
                throw RecoverableTurnInterruptionException("Failed to snapshot terminal ${observed.ref.value}.", it)
            } ?: StableSpawnTerminalResult.Failure("Unknown outcome: no snapshot for terminal ${observed.ref.value}.")
        }
    }
    host.confirmTerminalWrite(frontier, pending, result, startedAt) { complete(result) }
}

/** A lost reply is not permission to register a new deadline or issue a second completion. */
private suspend fun TurnOwner.Settlement.confirmTerminalWrite(
    before: MainTrackFrontier,
    original: PendingSpawnTerminal,
    result: StableSpawnTerminalResult?,
    startedAt: Instant,
    write: suspend () -> Unit,
) {
    try {
        write()
        recoveryProgress()
    } catch (failure: Exception) {
        if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
        val confirmed = recoveryOperation {
            val after = currentFrontier()
            val remaining = storage.getStateAndPendingAt(before.revertClock, after.mainTrackIndex).pending
            if (after.mainTrackIndex <= before.mainTrackIndex || original in remaining) false
            else if (result == null) remaining.filterIsInstance<PendingSpawnTerminalAwait>().any {
                it.callId == original.callId && it.itemId == original.itemId && it.terminalId == original.terminalId &&
                    it.startedAt == startedAt && it.arguments == original.arguments
            } else {
                val expected = StableSpawnTerminal(original.callId, original.itemId, original.arguments, result)
                storage.getCommitsIn(
                    (before.mainTrackIndex + 1)..after.mainTrackIndex,
                    setOf(CommitType.WorkCompletedTool), before.revertClock,
                ).any { it.commit == expected }
            }
        }
        if (!confirmed) throw RecoverableTurnInterruptionException(
            "Unconfirmed terminal write for ${original.callId} at $before.", failure,
        )
        recoveryOperation { publishRecoveredTerminalHead() }
    }
}
