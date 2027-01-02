package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstate.contract.readDurablePosition
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark

internal const val TerminalObservationBatchBudgetMillis: Long = 5_000L
internal const val TerminalPrepareDeadlineMillis: Long = 60_000L
internal const val TerminalEvidenceRetentionMillis: Long = 24L * 60L * 60L * 1000L

internal class InvalidTerminalHistory(message: String) : IllegalStateException(message)

internal fun Exception.propagateRecoveryFence() {
    if (this is CancellationException || this is StorageHandoff || this is InvalidTerminalHistory ||
        this is PositionChanged || this is ControlVersionDrift ||
        this is RevertClockMismatchException || this is MainTrackFrontierMismatchException ||
        this is PendingRecordMismatchException ||
        this is TurnInvalidException || this is TurnCancellingException ||
        this is TurnCompanionCorruptedException || this is TurnLiveSequenceExhaustedException ||
        this is TurnAgentDeletedException || this is TurnErrorAlreadyCommittedException ||
        this is AgentWriteDenied ||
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

/** Validated persisted `(terminalId, dispatchTicket, startedAt)` from a bound [PendingSpawnTerminal]. */
internal data class BoundTerminalIdentity(
    val ref: ScriptRunRef,
    val dispatchTicket: String,
    val startedAt: Instant,
)

internal fun requireValidStartedAt(startedAt: Instant?, context: String): Instant {
    if (startedAt == null || startedAt == Instant.DISTANT_PAST || startedAt == Instant.DISTANT_FUTURE) {
        throw InvalidTerminalHistory("Missing or invalid persisted terminal startedAt for $context.")
    }
    return startedAt
}

/** Reads persisted binding identity without scanning history or fabricating `startedAt`. */
internal fun PendingSpawnTerminal.boundTerminalOrNull(): BoundTerminalIdentity? {
    if (terminalId == null && dispatchTicket == null && startedAt == null) return null
    val ref = terminalId ?: throw InvalidTerminalHistory(
        "Bound PendingSpawnTerminal missing terminalId for call=$callId item=$itemId.",
    )
    val ticket = dispatchTicket?.takeIf(String::isNotBlank) ?: throw InvalidTerminalHistory(
        "Bound PendingSpawnTerminal missing dispatchTicket for call=$callId terminal=${ref.value}.",
    )
    val started = requireValidStartedAt(startedAt, "call=$callId item=$itemId terminal=${ref.value}")
    return BoundTerminalIdentity(ref, ticket, started)
}

internal fun PendingSpawnTerminal.requireBoundTerminal(): BoundTerminalIdentity =
    boundTerminalOrNull() ?: throw InvalidTerminalHistory(
        "Expected bound PendingSpawnTerminal for call=$callId item=$itemId.",
    )

internal fun PendingSpawnTerminalAwait.requireValidBindingStart(): Instant =
    requireValidStartedAt(startedAt, "await call=$callId item=$itemId terminal=${terminalId.value}")

/** Direct projection of persisted binding identities for all bound [PendingSpawnTerminal]s in [pending]. */
internal fun boundTerminalStarts(pending: List<PendingRecord>): Map<PendingSpawnTerminal, BoundTerminalIdentity> =
    buildMap {
        for (record in pending) {
            if (record is PendingSpawnTerminal) {
                record.boundTerminalOrNull()?.let { put(record, it) }
            }
        }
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

/**
 * Merges authoritative terminal exits in strict §5 order:
 * `inbound -> same-generation queue (same ref) -> event ledger (and PG read verdict)`.
 * Stops with [InvalidTerminalHistory] if two authoritative sources report conflicting exit facts.
 */
internal fun mergeAuthoritativeTerminalExits(
    refs: Set<ScriptRunRef>,
    inbound: EventOutcome.Occurred?,
    queued: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited>,
    ledger: Map<ScriptRunRef, EventOutcome.Occurred>,
    verdicts: Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> = emptyMap(),
): Map<ScriptRunRef, DynamicEventBody.ScriptRunExited> = buildMap {
    val inboundExit = inbound.terminalExit()
    for (ref in refs) {
        val sources = listOfNotNull(
            inboundExit?.takeIf { it.terminalId == ref },
            queued[ref]?.takeIf { it.terminalId == ref },
            ledger[ref].terminalExit()?.takeIf { it.terminalId == ref },
            verdicts[ref]?.takeIf { it.terminalId == ref },
        )
        val chosen = sources.firstOrNull() ?: continue
        for (other in sources) {
            val same = chosen.terminalId == other.terminalId && chosen.status == other.status &&
                (chosen.status != StableScriptRunExitedEvent.Status.Exited || chosen.exitCode == other.exitCode)
            if (!same) throw InvalidTerminalHistory("Contradictory terminal exit facts for ${ref.value}: $chosen vs $other.")
        }
        put(ref, chosen)
    }
}

internal fun checkSnapshotExitConsistency(
    ref: ScriptRunRef,
    exit: DynamicEventBody.ScriptRunExited,
    snapshot: SpawnTerminalOutput?,
) {
    if (!snapshot.isFinalExit || exit.status == StableScriptRunExitedEvent.Status.Disconnected) return
    val statusMatches = when (exit.status) {
        StableScriptRunExitedEvent.Status.Exited -> snapshot?.status == TerminalExecutionStatus.Exited
        StableScriptRunExitedEvent.Status.Killed -> snapshot?.status == TerminalExecutionStatus.Killed
        StableScriptRunExitedEvent.Status.Disconnected -> true
    }
    val codeMatches = exit.status != StableScriptRunExitedEvent.Status.Exited ||
        snapshot?.exitCode == null || exit.exitCode == null || snapshot.exitCode == exit.exitCode
    if (!statusMatches || !codeMatches) {
        throw InvalidTerminalHistory(
            "Terminal ${ref.value} snapshot (${snapshot?.status}/${snapshot?.exitCode}) contradicts authoritative exit (${exit.status}/${exit.exitCode}).",
        )
    }
}

internal fun unsampledRunningTerminalOutput(ref: ScriptRunRef, args: SpawnTerminalArguments): SpawnTerminalOutput =
    SpawnTerminalOutput(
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
                    is Sample.Returned -> if (arguments.timeout == 0L) TerminalOutputIssue.Unsampled else TerminalOutputIssue.Lost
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

/**
 * T-owned mutating freeze adjudication (`PG exit -> Redis freezePreparingTicket -> PG re-read`).
 * Never call this on W's read-only Δ preview path; use [WaitingProjection.previewDeltaReadOnly].
 */
internal suspend fun SpawnTerminalClient.adjudicateBindingWithFreeze(
    pending: PendingSpawnTerminal,
    closing: Boolean,
    batchDeadline: TimeMark? = null,
): TerminalObservation {
    val bound = pending.requireBoundTerminal()
    val ref = bound.ref
    val ticket = bound.dispatchTicket
    val startedAt = bound.startedAt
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
            return TerminalObservation(
                ref, startedAt, args,
                TerminalObservation.Sample.Returned(unsampledRunningTerminalOutput(ref, args)),
                decision = decision,
            )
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

/** Narrow persistent read/write surface replacing `TurnOwner.Settlement` without deriving a new owner. */
internal interface TerminalSettlementAccess {
    val storage: MutableKodexAgentStorage
    val leaseId: String
    suspend fun readPosition(): DurablePosition = storage.readDurablePosition()
    suspend fun currentControls(): RawControlsSnapshot
    suspend fun readTerminalExits(refs: Set<ScriptRunRef>): Map<ScriptRunRef, EventOutcome.Occurred> =
        (storage as? DynamicEventAgentStorage)?.readTerminalExits(refs).orEmpty()

    /** Conditionally transitions [pending] to [PendingSpawnTerminalAwait] preserving original [startedAt]. */
    suspend fun transitionToAwait(
        expected: ExecutionBoundary,
        pending: PendingSpawnTerminal,
        startedAt: Instant,
    ): TerminalAwaitTransition

    /** Conditionally settles [pending] with [result] fenced to [expected] clocks, lease, and pending record. */
    suspend fun completeTerminal(
        expected: ExecutionBoundary,
        pending: PendingSpawnTerminal,
        result: StableSpawnTerminalResult,
    ): Long

    suspend fun onRecoveredWriteConfirmed() {}
}

internal fun terminalSettlementAccess(
    storage: MutableKodexAgentStorage,
    leaseId: String,
    currentControls: suspend () -> RawControlsSnapshot,
    clock: Clock,
    onRecoveredWriteConfirmed: suspend () -> Unit = {},
): TerminalSettlementAccess {
    require(leaseId.isNotBlank()) { "leaseId must not be blank." }
    return object : TerminalSettlementAccess {
        override val storage: MutableKodexAgentStorage = storage
        override val leaseId: String = leaseId
        override suspend fun currentControls(): RawControlsSnapshot = currentControls.invoke()
        override suspend fun onRecoveredWriteConfirmed() = onRecoveredWriteConfirmed.invoke()

        override suspend fun transitionToAwait(
            expected: ExecutionBoundary,
            pending: PendingSpawnTerminal,
            startedAt: Instant,
        ): TerminalAwaitTransition {
            require(expected.status == TurnStatus.Open) { "Terminal await transition requires an open turn." }
            require(pending in expected.pending.items) { "PendingSpawnTerminal is not present at expected boundary." }
            val bound = pending.requireBoundTerminal()
            require(startedAt == bound.startedAt) {
                "Await transition must preserve persisted startedAt=${bound.startedAt}, got $startedAt."
            }
            require(pending.arguments.timeout > 0L) { "Await transition requires positive timeout." }
            val now = clock.now()
            val dynamic = storage as? DynamicEventAgentStorage
            return if (dynamic != null) {
                dynamic.replacePendingWithTerminalAwaitIfAt(
                    expected.frontier.revertClock, expected.frontier.turnClock, leaseId,
                    pending, bound.startedAt, pending.arguments.timeout, now,
                )
            } else {
                val newPending = PendingSpawnTerminalAwait(
                    pending.callId, pending.itemId, pending.arguments,
                    bound.ref, bound.startedAt, now + pending.arguments.timeout.seconds,
                )
                val idx = storage.replacePendingIfAt(
                    expected.frontier.revertClock, expected.frontier.turnClock,
                    pending, newPending, now, leaseId,
                )
                TerminalAwaitTransition(idx, newPending)
            }
        }

        override suspend fun completeTerminal(
            expected: ExecutionBoundary,
            pending: PendingSpawnTerminal,
            result: StableSpawnTerminalResult,
        ): Long {
            require(expected.status == TurnStatus.Open) { "Terminal completion requires an open turn." }
            require(pending in expected.pending.items) { "PendingSpawnTerminal is not present at expected boundary." }
            return storage.settlePendingIfAt(
                expected.frontier.revertClock, expected.frontier.turnClock, pending,
                completed = StableSpawnTerminal(pending.callId, pending.itemId, pending.arguments, result),
                timestamp = clock.now(),
                expectedLeaseId = leaseId,
            )
        }
    }
}

internal suspend fun recoverBoundPendingSpawnTerminal(
    access: TerminalSettlementAccess,
    expected: ExecutionBoundary,
    pending: PendingSpawnTerminal,
    spawnTerminalClient: SpawnTerminalClient,
    clock: Clock,
    batchDeadline: TimeMark? = null,
) {
    require(expected.status == TurnStatus.Open) { "Bound terminal recovery requires an open turn." }
    require(pending in expected.pending.items) { "PendingSpawnTerminal is not present at expected boundary." }
    val bound = pending.requireBoundTerminal()
    var observed = spawnTerminalClient.adjudicateBindingWithFreeze(
        pending = pending,
        closing = false,
        batchDeadline = batchDeadline,
    )
    val decision = observed.decision
    val args = pending.arguments
    val result = when {
        decision is BoundTerminalRecoveryResult.UnknownOutcome -> StableSpawnTerminalResult.Failure(decision.message)
        decision.isExited -> checkNotNull(observed.output(clock, null))
        else -> {
            val queued = recoveryOperation { access.currentControls() }.terminalExits(expected.frontier.revertClock)
            val ledger = recoveryOperation { access.readTerminalExits(setOf(bound.ref)) }
            val exit = mergeAuthoritativeTerminalExits(
                refs = setOf(bound.ref),
                inbound = null,
                queued = queued,
                ledger = ledger,
            )[bound.ref]
            if (args.timeout > 0L) {
                if (exit == null) {
                    access.confirmTerminalWrite(expected, pending, expectedAwaitStartedAt = bound.startedAt, expectedResult = null) {
                        access.transitionToAwait(expected, pending, bound.startedAt)
                    }
                    return
                }
                observed = if (batchDeadline != null) {
                    spawnTerminalClient.observeTerminalWithBudget(bound.ref, args, bound.startedAt, batchDeadline)
                } else {
                    spawnTerminalClient.observeTerminal(bound.ref, args, bound.startedAt)
                }
            }
            if (exit != null) checkSnapshotExitConsistency(bound.ref, exit, observed.snapshot)
            observed.output(clock, exit) ?: observed.error?.let {
                throw RecoverableTurnInterruptionException("Failed to snapshot terminal ${bound.ref.value}.", it)
            } ?: StableSpawnTerminalResult.Failure("Unknown outcome: no snapshot for terminal ${bound.ref.value}.")
        }
    }
    access.confirmTerminalWrite(expected, pending, expectedAwaitStartedAt = null, expectedResult = result) {
        access.completeTerminal(expected, pending, result)
    }
}

/** A lost reply is not permission to register a new deadline or issue a second completion. */
internal suspend fun TerminalSettlementAccess.confirmTerminalWrite(
    before: ExecutionBoundary,
    original: PendingSpawnTerminal,
    expectedAwaitStartedAt: Instant?,
    expectedResult: StableSpawnTerminalResult?,
    write: suspend () -> Unit,
) {
    require((expectedAwaitStartedAt == null) != (expectedResult == null)) {
        "confirmTerminalWrite requires exactly one of expectedAwaitStartedAt or expectedResult."
    }
    val bound = original.requireBoundTerminal()
    if (expectedAwaitStartedAt != null) {
        require(expectedAwaitStartedAt == bound.startedAt) {
            "Expected await startedAt must match original binding startedAt."
        }
    }
    try {
        write()
        recoveryProgress()
    } catch (failure: Exception) {
        if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
        val confirmed = recoveryOperation {
            val after = readPosition()
            val afterFrontier = after.boundary.frontier
            val remaining = after.execution.pending
            if (afterFrontier.revertClock != before.frontier.revertClock ||
                afterFrontier.mainTrackIndex <= before.frontier.mainTrackIndex ||
                original in remaining
            ) {
                false
            } else if (expectedResult == null) {
                remaining.filterIsInstance<PendingSpawnTerminalAwait>().any {
                    it.callId == original.callId && it.itemId == original.itemId &&
                        it.terminalId == bound.ref && it.startedAt == expectedAwaitStartedAt &&
                        it.arguments == original.arguments
                }
            } else {
                val expectedCommit = StableSpawnTerminal(original.callId, original.itemId, original.arguments, expectedResult)
                storage.getCommitsIn(
                    (before.frontier.mainTrackIndex + 1)..afterFrontier.mainTrackIndex,
                    setOf(CommitType.WorkCompletedTool),
                    before.frontier.revertClock,
                ).any { it.commit == expectedCommit }
            }
        }
        if (!confirmed) throw RecoverableTurnInterruptionException(
            "Unconfirmed terminal write for ${original.callId} at ${before.frontier}.", failure,
        )
        recoveryOperation { onRecoveredWriteConfirmed() }
    }
}
