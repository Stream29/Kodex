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
import io.github.stream29.kodex.tool.spawnterminal.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

internal class InvalidTerminalHistory(message: String) : IllegalStateException(message)

internal fun Exception.propagateRecoveryFence() {
    if (this is InvalidTerminalHistory || this is TurnInvalidException || this is TurnCancellingException ||
        isProviderWriteOwnershipLost()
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

internal fun EventOutcome?.terminalExit(): DynamicEventBody.TerminalExited? {
    if (this !is EventOutcome.Occurred) return null
    val body = try {
        decodeBody() as? DynamicEventBody.TerminalExited
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    return body.takeIf { eventId == DynamicEventId.Exited(it.terminalId).encode() }
}

internal fun RawControlsSnapshot.terminalExits(
    epoch: RevertClock,
    inbound: EventOutcome.Occurred? = null,
): Map<EnvironmentTerminalRef, DynamicEventBody.TerminalExited> = buildMap {
    for (entry in this@terminalExits.entries) {
        val steer = (entry as? QueuedControlEntry.Valid)?.control as? TurnControl.Steer ?: continue
        if (steer.targetEpoch != null && steer.targetEpoch != epoch) continue
        val exit = steer.occurredEvent.terminalExit() ?: continue
        put(exit.terminalId, exit)
    }
    inbound.terminalExit()?.let { put(it.terminalId, it) }
}

internal val SpawnTerminalOutput?.isFinalExit: Boolean
    get() = this != null && status != null && status != TerminalExecutionStatus.Running

internal data class TerminalObservation(
    val ref: EnvironmentTerminalRef,
    val startedAt: Instant,
    val arguments: SpawnTerminalArguments,
    val snapshot: SpawnTerminalOutput?,
    val error: Exception? = null,
    val decision: BoundTerminalRecoveryResult? = null,
) {
    fun output(clock: Clock, exit: DynamicEventBody.TerminalExited?): StableSpawnTerminalResult.Output? {
        val elapsed = (clock.now() - startedAt).inWholeMilliseconds.coerceAtLeast(0L) / 1_000.0
        val value = if (exit != null && exit.terminalId == ref) {
            SpawnTerminalOutput(
                chunkId = snapshot?.chunkId ?: Random.nextInt(0x1000000).toString(16).padStart(6, '0'),
                wallTimeSeconds = elapsed,
                exitCode = exit.exitCode,
                originalTokenCount = snapshot?.originalTokenCount ?: 0L,
                output = snapshot?.output.orEmpty(),
                terminalId = ref,
                shell = snapshot?.shell ?: arguments.shell,
                status = when (exit.status) {
                    StableTerminalExitedEvent.Status.Exited -> TerminalExecutionStatus.Exited
                    StableTerminalExitedEvent.Status.Killed -> TerminalExecutionStatus.Killed
                    StableTerminalExitedEvent.Status.Disconnected -> TerminalExecutionStatus.Disconnected
                },
                exitedEventId = DynamicEventId.Exited(ref).encode(),
            )
        } else snapshot?.copy(
            wallTimeSeconds = elapsed,
            terminalId = ref,
            timedOut = snapshot.timedOut && !snapshot.isFinalExit,
            exitedEventId = DynamicEventId.Exited(ref).encode(),
        ) ?: return null
        return StableSpawnTerminalResult.Output(value)
    }

    fun awaitCommit(
        pending: PendingSpawnTerminalAwait,
        clock: Clock,
        exit: DynamicEventBody.TerminalExited?,
        timedOut: Boolean,
    ): StableSpawnTerminal {
        val result = output(clock, exit)
        if (result == null && error != null) throw error
        val adjusted = if (result != null && result.value.status == TerminalExecutionStatus.Running && timedOut) {
            StableSpawnTerminalResult.Output(result.value.copy(timedOut = true))
        } else result ?: StableSpawnTerminalResult.Failure("Terminal ${ref.value} is no longer available.")
        return StableSpawnTerminal(pending.callId, pending.itemId, arguments, adjusted)
    }
}

internal suspend fun SpawnTerminalClient.observeTerminal(
    ref: EnvironmentTerminalRef,
    args: SpawnTerminalArguments,
    startedAt: Instant,
    timedOut: Boolean = false,
): TerminalObservation {
    val observation = try {
        val snapshot = snapshotTerminal(ref, args.maxOutputTokens, startedAt, timedOut)
        TerminalObservation(ref, startedAt, args, snapshot?.takeIf { it.terminalId == null || it.terminalId == ref })
    } catch (failure: Exception) {
        failure.propagateRecoveryFence()
        TerminalObservation(ref, startedAt, args, null, failure)
    }
    recoveryProgress()
    return observation
}

internal suspend fun SpawnTerminalClient.observeBinding(
    pending: PendingSpawnTerminal,
    startedAt: Instant,
    closing: Boolean,
): TerminalObservation {
    val ref = checkNotNull(pending.terminalId)
    val ticket = checkNotNull(pending.dispatchTicket)
    val args = pending.arguments
    suspend fun decide() = recoveryOperation {
        recoverBoundTerminal(args, ref, ticket).also {
            if (it is BoundTerminalRecoveryResult.Unavailable) throw RecoverableTurnInterruptionException(it.message)
        }
    }
    var decision = decide()
    var observation = TerminalObservation(ref, startedAt, args, null)
    if (decision == BoundTerminalRecoveryResult.Running && (closing || args.timeout == 0L)) {
        observation = observeTerminal(ref, args, startedAt)
        if (args.timeout == 0L && observation.snapshot == null) decision = decide()
    }
    if (decision is BoundTerminalRecoveryResult.Exited) {
        return TerminalObservation(ref, startedAt, args, decision.output, decision = decision)
    }
    return observation.copy(decision = decision)
}

internal suspend fun recoverBoundPendingSpawnTerminal(
    host: RuntimeProviderHost,
    pending: PendingSpawnTerminal,
    spawnTerminalClient: SpawnTerminalClient,
    clock: Clock,
    startedAt: Instant,
    frontier: MainTrackFrontier,
    cleanup: Boolean,
    complete: suspend (StableSpawnTerminalResult) -> Unit,
) {
    var observed = spawnTerminalClient.observeBinding(pending, startedAt, closing = false)
    val decision = observed.decision
    val args = pending.arguments
    val result = when (decision) {
        is BoundTerminalRecoveryResult.UnknownOutcome -> StableSpawnTerminalResult.Failure(decision.message)
        is BoundTerminalRecoveryResult.Exited -> checkNotNull(observed.output(clock, null))
        else -> {
            val exit = recoveryOperation { host.controls.refresh() }.terminalExits(frontier.revertClock)[observed.ref]
            if (args.timeout > 0L) {
                if (exit == null) {
                    host.confirmTerminalWrite(frontier, pending, cleanup, null, startedAt) {
                        host.replacePendingWithTerminalAwait(pending, startedAt, args.timeout, cleanup, recovering = true)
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
    host.confirmTerminalWrite(frontier, pending, cleanup, result, startedAt) { complete(result) }
}

/** A lost reply is not permission to register a new deadline or issue a second completion. */
private suspend fun RuntimeProviderHost.confirmTerminalWrite(
    before: MainTrackFrontier,
    original: PendingSpawnTerminal,
    cleanup: Boolean,
    result: StableSpawnTerminalResult?,
    startedAt: Instant,
    write: suspend () -> Unit,
) {
    try {
        write()
        recoveryProgress()
    } catch (failure: Exception) {
        if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
        val view = if (cleanup) pendingCleanupHost() else this
        val confirmed = recoveryOperation {
            val after = view.currentFrontier()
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
