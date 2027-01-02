package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffAgentRow
import io.github.stream29.kodex.agentstorage.postgres.MissingRetainedHandoffRecoveryResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.recoverMissingRetainedCancellingHandoff
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.currentUserOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Returns `true` iff [this] atomic Redis observation proves every runtime artifact (live turn,
 * lease deadline, retained state, active Watchdog claim, raw companion entry, and companion check)
 * is cleanly absent for §3.5 step 5 receipt-only recovery.
 */
internal fun LiveTurnObservationSnapshot.isCleanlyAbsentForRecovery(): Boolean =
    companionCheck == LiveTurnCompanionCheck.Absent &&
        observation.liveTurn == null &&
        observation.liveLeaseDeadlineMs == null &&
        observation.retainedState == null &&
        !observation.hasActiveClaim &&
        observation.rawCompanion == null

/**
 * Authoritative single-row outcome of §3.5 step 5 missing-retained receipt recovery for one
 * [CancellingHandoffAgentRow].
 *
 * Never fabricates `LiveTurnState.Idle` from empty Redis or `!turnOpen`, never swallows the locked
 * PG `cancelling_handoff_pending` flag on blocked/aborted outcomes, and only authorizes releasing
 * the handoff obligation on [ClearedByReceipt] or [AlreadyCleared].
 */
internal sealed interface CloudMissingRetainedRecoveryResult {
    /** `true` iff PG proved `cancelling_handoff_pending == false` for the expected `(revertClock, turnClock)`. */
    val allowsRecoveryRelease: Boolean
        get() = this is ClearedByReceipt || this is AlreadyCleared

    /**
     * Authoritative preserved PG `cancelling_handoff_pending` state after this attempt (`null` only
     * when the row was missing, deleting, or inaccessible in [NotAccessible]).
     */
    val cancellingHandoffStillPending: Boolean?
        get() = when (this) {
            is ClearedByReceipt, is AlreadyCleared -> false
            is BlockedNoFailureReceipt,
            is RedisNotEmpty,
            is CompanionCorrupted,
            is RunIdChanged,
            is Superseded,
            is RunIdUnbound,
            -> true
            is ClockMismatch -> actual.cancellingHandoffPending
            NotAccessible -> null
        }

    /**
     * PG locked `(revertClock, turnClock)` matched, a real committed `Completed.Failure` receipt
     * (`turn-failure:<revertClock>:<turnClock>`) existed, Redis live/retained/claim/companion were
     * freshly confirmed cleanly absent under the same `verifiedRunId` while holding the PG lock,
     * and `cancelling_handoff_pending` was atomically cleared to `false` without appending history,
     * emitting completion events, or advancing `durable_version`.
     */
    data class ClearedByReceipt(
        val revertClock: RevertClock,
        val turnClock: TurnClock,
        val receiptCommitIndex: Long,
        val verifiedRunId: RedisServerRunId,
        val observedAtMs: Long,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(turnClock.value > 0L) { "ClearedByReceipt requires positive turnClock, got ${turnClock.value}." }
            require(receiptCommitIndex > 0L) {
                "ClearedByReceipt requires positive receiptCommitIndex, got $receiptCommitIndex."
            }
        }
    }

    /** Locked PG `(revertClock, turnClock)` matched and `cancelling_handoff_pending` was already `false`. */
    data class AlreadyCleared(
        val revertClock: RevertClock,
        val turnClock: TurnClock,
        val verifiedRunId: RedisServerRunId,
        val observedAtMs: Long,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(turnClock.value > 0L) { "AlreadyCleared requires positive turnClock, got ${turnClock.value}." }
        }
    }

    /**
     * Redis was confirmed cleanly absent, but PG still holds `cancelling_handoff_pending = true`
     * with no matching `Completed.Failure` receipt for `(revertClock, turnClock)`; flag remains
     * `true` and recovery must stay blocked (empty Redis alone never clears the obligation).
     */
    data class BlockedNoFailureReceipt(
        val pgStatus: TurnHandoffStatus,
        val verifiedRunId: RedisServerRunId,
        val observedAtMs: Long,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "BlockedNoFailureReceipt requires pgStatus.cancellingHandoffPending == true."
            }
        }
    }

    /**
     * Fresh Redis inspection observed a live turn, lease deadline, retained state, active Watchdog
     * claim, or companion entry; PG `cancelling_handoff_pending = true` was preserved untouched.
     */
    data class RedisNotEmpty(
        val pgStatus: TurnHandoffStatus,
        val observation: LiveTurnObservationSnapshot,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "RedisNotEmpty requires pgStatus.cancellingHandoffPending == true."
            }
        }
    }

    /**
     * Fresh Redis inspection detected companion corruption; [CloudTurnRecoveryGate.reportCompanionCorruption]
     * was notified and PG `cancelling_handoff_pending = true` was preserved untouched.
     */
    data class CompanionCorrupted(
        val pgStatus: TurnHandoffStatus,
        val reason: LiveTurnCompanionCorruption,
        val observation: LiveTurnObservationSnapshot,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "CompanionCorrupted requires pgStatus.cancellingHandoffPending == true."
            }
        }
    }

    /**
     * Fresh Redis `INFO server` `run_id` disagreed with [expectedRunId]; PG
     * `cancelling_handoff_pending = true` was preserved untouched so recovery restarts on the new run.
     */
    data class RunIdChanged(
        val pgStatus: TurnHandoffStatus,
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "RunIdChanged requires pgStatus.cancellingHandoffPending == true."
            }
            require(expectedRunId != observedRunId) {
                "RunIdChanged requires distinct expectedRunId and observedRunId."
            }
        }
    }

    /**
     * Recovery attempt was superseded or gate left `Recovering` before PG committed clearance; PG
     * `cancelling_handoff_pending = true` was preserved untouched.
     */
    data class Superseded(
        val pgStatus: TurnHandoffStatus,
        val currentAttempt: CloudRecoveryAttempt?,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "Superseded requires pgStatus.cancellingHandoffPending == true."
            }
        }
    }

    /** Supplied [attempt] had no bound `targetRunId`; PG `cancelling_handoff_pending = true` was untouched. */
    data class RunIdUnbound(
        val pgStatus: TurnHandoffStatus,
        val attempt: CloudRecoveryAttempt,
    ) : CloudMissingRetainedRecoveryResult {
        init {
            require(pgStatus.cancellingHandoffPending) {
                "RunIdUnbound requires pgStatus.cancellingHandoffPending == true."
            }
        }
    }

    /** Locked PG `(revertClock, turnClock)` drifted from the scanned row; flag was left untouched. */
    data class ClockMismatch(
        val actual: TurnHandoffStatus,
    ) : CloudMissingRetainedRecoveryResult

    /**
     * Agent is missing, owner/tenant is deleting, or caller authorization/tenant isolation denied
     * access; no state was mutated or disclosed across tenant boundaries.
     */
    data object NotAccessible : CloudMissingRetainedRecoveryResult
}

private sealed interface LiveAbsenceProbe {
    data class CleanlyAbsent(val snapshot: LiveTurnObservationSnapshot) : LiveAbsenceProbe
    data class RedisNotEmpty(val snapshot: LiveTurnObservationSnapshot) : LiveAbsenceProbe
    data class CompanionCorrupted(
        val reason: LiveTurnCompanionCorruption,
        val snapshot: LiveTurnObservationSnapshot,
    ) : LiveAbsenceProbe

    data class RunIdChanged(val observedRunId: RedisServerRunId) : LiveAbsenceProbe
    data class Superseded(val currentAttempt: CloudRecoveryAttempt?) : LiveAbsenceProbe
}

private fun currentActiveRecoveryAttemptOrNull(gate: CloudTurnRecoveryGate): CloudRecoveryAttempt? =
    (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt

private suspend fun probeRedisCleanlyAbsentLive(
    agentId: AgentId,
    expectedRunId: RedisServerRunId,
    attempt: CloudRecoveryAttempt,
    gate: CloudTurnRecoveryGate,
    turnStore: RedisTurnStoreHandle,
): LiveAbsenceProbe {
    currentCoroutineContext().ensureActive()
    val beforeAttempt = currentActiveRecoveryAttemptOrNull(gate)
    if (beforeAttempt != attempt) {
        return LiveAbsenceProbe.Superseded(beforeAttempt)
    }
    val observedRunId = turnStore.readServerRunId()
    if (observedRunId != expectedRunId) {
        return LiveAbsenceProbe.RunIdChanged(observedRunId)
    }
    val snapshot = turnStore.inspectLiveTurnObservation(agentId)
    val check = snapshot.companionCheck
    if (check is LiveTurnCompanionCheck.Corrupted) {
        gate.reportCompanionCorruption(check.reason, agentId)
        return LiveAbsenceProbe.CompanionCorrupted(check.reason, snapshot)
    }
    if (!snapshot.isCleanlyAbsentForRecovery()) {
        return LiveAbsenceProbe.RedisNotEmpty(snapshot)
    }
    val afterAttempt = currentActiveRecoveryAttemptOrNull(gate)
    if (afterAttempt != attempt) {
        return LiveAbsenceProbe.Superseded(afterAttempt)
    }
    return LiveAbsenceProbe.CleanlyAbsent(snapshot)
}

private fun LiveAbsenceProbe.toBlockedResult(
    pgStatus: TurnHandoffStatus,
    expectedRunId: RedisServerRunId,
): CloudMissingRetainedRecoveryResult = when (this) {
    is LiveAbsenceProbe.CleanlyAbsent -> CloudMissingRetainedRecoveryResult.BlockedNoFailureReceipt(
        pgStatus = pgStatus,
        verifiedRunId = expectedRunId,
        observedAtMs = snapshot.observedAtMs,
    )
    is LiveAbsenceProbe.RedisNotEmpty -> CloudMissingRetainedRecoveryResult.RedisNotEmpty(
        pgStatus = pgStatus,
        observation = snapshot,
    )
    is LiveAbsenceProbe.CompanionCorrupted -> CloudMissingRetainedRecoveryResult.CompanionCorrupted(
        pgStatus = pgStatus,
        reason = reason,
        observation = snapshot,
    )
    is LiveAbsenceProbe.RunIdChanged -> CloudMissingRetainedRecoveryResult.RunIdChanged(
        pgStatus = pgStatus,
        expectedRunId = expectedRunId,
        observedRunId = observedRunId,
    )
    is LiveAbsenceProbe.Superseded -> CloudMissingRetainedRecoveryResult.Superseded(
        pgStatus = pgStatus,
        currentAttempt = currentAttempt,
    )
}

/**
 * Executes §3.5 step 5 receipt-verified recovery for one PG [CancellingHandoffAgentRow] under
 * [attempt] and [gate].
 *
 * Enforces caller authorization/tenant isolation before probing Redis, verifies live Redis
 * `run_id`, lease, retained state, active Watchdog claim, and companion absence both before
 * acquiring the PG lock and again live via `suspend` re-check inside PG's `FOR NO KEY UPDATE`
 * transaction (`recoverMissingRetainedCancellingHandoff`), without `runBlocking`, cached out-of-lock
 * booleans, secondary transactions, or polling. Never infers `Idle` from empty Redis or `!turnOpen`.
 */
internal suspend fun recoverMissingRetainedCancellingHandoffRow(
    row: CancellingHandoffAgentRow,
    attempt: CloudRecoveryAttempt,
    gate: CloudTurnRecoveryGate,
    database: PostgresDatabase,
    turnStore: RedisTurnStoreHandle,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudMissingRetainedRecoveryResult {
    currentCoroutineContext().ensureActive()
    val expectedRunId = attempt.targetRunId
        ?: return CloudMissingRetainedRecoveryResult.RunIdUnbound(pgStatus = row.status, attempt = attempt)
    val initialAttempt = currentActiveRecoveryAttemptOrNull(gate)
    if (initialAttempt != attempt) {
        return CloudMissingRetainedRecoveryResult.Superseded(pgStatus = row.status, currentAttempt = initialAttempt)
    }
    val caller = currentUserOrNull()
    if (caller != null) {
        if (caller.tenantId != row.tenantId) {
            return CloudMissingRetainedRecoveryResult.NotAccessible
        }
        val decision = database.reviewAgentTarget(row.agentId, AgentAction.Control)
        if (decision !is AgentAccessDecision.Allowed) {
            return CloudMissingRetainedRecoveryResult.NotAccessible
        }
    }
    val preLockProbe = probeRedisCleanlyAbsentLive(
        agentId = row.agentId,
        expectedRunId = expectedRunId,
        attempt = attempt,
        gate = gate,
        turnStore = turnStore,
    )
    if (preLockProbe !is LiveAbsenceProbe.CleanlyAbsent) {
        return preLockProbe.toBlockedResult(pgStatus = row.status, expectedRunId = expectedRunId)
    }
    var inLockProbe: LiveAbsenceProbe? = null
    val pgResult = database.recoverMissingRetainedCancellingHandoff(
        agentId = row.agentId,
        expectedRevertClock = row.revertClock,
        expectedTurnClock = row.turnClock,
        expectedTenantId = row.tenantId,
        dispatcher = dispatcher,
    ) {
        inLockProbe = null
        val freshProbe = probeRedisCleanlyAbsentLive(
            agentId = row.agentId,
            expectedRunId = expectedRunId,
            attempt = attempt,
            gate = gate,
            turnStore = turnStore,
        )
        inLockProbe = freshProbe
        freshProbe is LiveAbsenceProbe.CleanlyAbsent
    }
    return when (pgResult) {
        is MissingRetainedHandoffRecoveryResult.ClearedByReceipt -> {
            val confirmed = checkNotNull(inLockProbe as? LiveAbsenceProbe.CleanlyAbsent) {
                "ClearedByReceipt requires an in-lock CleanlyAbsent Redis verification for ${row.agentId}."
            }
            CloudMissingRetainedRecoveryResult.ClearedByReceipt(
                revertClock = pgResult.revertClock,
                turnClock = pgResult.turnClock,
                receiptCommitIndex = pgResult.receiptCommitIndex,
                verifiedRunId = expectedRunId,
                observedAtMs = confirmed.snapshot.observedAtMs,
            )
        }
        is MissingRetainedHandoffRecoveryResult.AlreadyCleared ->
            CloudMissingRetainedRecoveryResult.AlreadyCleared(
                revertClock = pgResult.revertClock,
                turnClock = pgResult.turnClock,
                verifiedRunId = expectedRunId,
                observedAtMs = preLockProbe.snapshot.observedAtMs,
            )
        is MissingRetainedHandoffRecoveryResult.ClockMismatch ->
            CloudMissingRetainedRecoveryResult.ClockMismatch(actual = pgResult.actual)
        MissingRetainedHandoffRecoveryResult.NotAccessible ->
            CloudMissingRetainedRecoveryResult.NotAccessible
        is MissingRetainedHandoffRecoveryResult.BlockedUnconfirmed -> {
            val probe = inLockProbe
            if (probe == null || probe is LiveAbsenceProbe.CleanlyAbsent) {
                CloudMissingRetainedRecoveryResult.BlockedNoFailureReceipt(
                    pgStatus = pgResult.status,
                    verifiedRunId = expectedRunId,
                    observedAtMs = probe?.snapshot?.observedAtMs
                        ?: preLockProbe.snapshot.observedAtMs,
                )
            } else {
                probe.toBlockedResult(pgStatus = pgResult.status, expectedRunId = expectedRunId)
            }
        }
    }
}
