package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStopWithHead
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionState
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnRejection
import io.github.stream29.kodex.agentturn.contract.PreSealHandoffDecision
import io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.inspectClaimedPostgresAgentSnapshot
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Required atomic lower-layer capabilities that [CloudTurnRecoveryActions] cannot fabricate safely
 * without violating §3.4–3.5 fencing or expanding protocol/store contracts.
 *
 * When a candidate requires one of these capabilities and the corresponding port is not wired,
 * [CloudTurnRecoveryActions] fails closed and preserves recovery blocking instead of clearing Redis
 * unconditionally or starting normal non-cancelling execution.
 */
internal enum class CloudRecoveryActionCapability {
    /**
     * Targeted single-agent Watchdog claim matching optional `(expectedLeaseId, expectedTurnClock)`.
     * Current `TurnStore` only exposes global batch `claimExpiredWatchdog(limit)`.
     */
    TargetedWatchdogClaim,

    /**
     * Recovery-fenced cancelling-takeover-only inheritance settler (`settleInherited` -> 4-branch
     * PG settlement -> `releaseAndWake(..., stopSettled = true)` only after PG clearance) that
     * cannot acquire a fresh non-cancelling `Running` turn if a competitor already cleared Redis.
     */
    PriorityCancellingHandoffSettler,

    /**
     * Atomic Redis `(expectedLeaseId, expectedTurnClock)` conditional stale-execution cleanup that
     * preserves `:controls`, `:controls_ver`, and `:admission`, and can clear older-clock retained
     * `Cancelling` or unexpired stale/closed turns without unconditional `clearDeletedAgentWork`.
     */
    ConditionalStaleExecutionCleaner,
}

/**
 * Narrow port for atomically claiming one expired Watchdog entry strictly for [agentId] matching
 * optional `(expectedLeaseId, expectedTurnClock)` without claiming unrelated agents.
 */
internal fun interface CloudTargetedWatchdogClaimPort {
    suspend fun claimExpiredForAgent(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        expectedTurnClock: TurnClock?,
    ): WatchdogEntry?
}

/** Outcome of running recovery-fenced cancelling-takeover-only settlement for one retained handoff. */
internal sealed interface CloudCancellingHandoffSettlementAttempt {
    /**
     * Replacement lease atomically took over only the matching retained cancelling turn, ran
     * `settleInherited` (confirming `p:<k> -> i:<k>:0` and 4-branch PG clearance), and released
     * Redis with `stopSettled = true` only after PG confirmed `cancelling_handoff_pending = false`.
     */
    data class Settled(val turnClock: TurnClock) : CloudCancellingHandoffSettlementAttempt {
        init {
            require(turnClock.value > 0L) {
                "CloudCancellingHandoffSettlementAttempt.Settled requires positive turnClock, got ${turnClock.value}."
            }
        }
    }

    /** A concurrent worker lease already took over the same cancelling turn and currently owns it live. */
    data class LiveTakeoverInProgress(val activeLeaseId: TurnLeaseId) : CloudCancellingHandoffSettlementAttempt

    /** The matching retained cancelling state disappeared before takeover; scanner must re-read PG and Redis. */
    data object AlreadyCleared : CloudCancellingHandoffSettlementAttempt

    /** Redis rejected takeover because an expired lease or Watchdog claim is still pending handoff. */
    data class RecoveryPending(val detail: String) : CloudCancellingHandoffSettlementAttempt

    /** PG settlement remained `Unconfirmed`; both PG handoff obligation and Redis retained state were preserved. */
    data class Unconfirmed(val detail: String) : CloudCancellingHandoffSettlementAttempt

    /** Companion integrity violation observed during takeover; fail-closed to §3.5 recovery. */
    data class CompanionCorrupted(val reason: LiveTurnCompanionCorruption) : CloudCancellingHandoffSettlementAttempt

    /** Local process cannot execute runtime inheritance (for example, API-only node without worker runtime). */
    data class Unavailable(val detail: String) : CloudCancellingHandoffSettlementAttempt
}

/**
 * Narrow port for priority cancelling-handoff settlement reusing runtime inheritance (`settleInherited`)
 * under exact `(agentId, pgStatus.turnClock, retained.leaseId)` fencing without ever starting a fresh
 * non-cancelling `Running` turn while [CloudTurnRecoveryGate] is closed.
 */
internal fun interface CloudPriorityCancellingHandoffSettler {
    suspend fun settleRetainedCancellingHandoff(
        agentId: AgentId,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        retained: TurnState.Active,
    ): CloudCancellingHandoffSettlementAttempt
}

/** Outcome of atomic `(expectedLeaseId, expectedTurnClock)` conditional stale Redis cleanup. */
internal sealed interface CloudConditionalStaleCleanupResult {
    /** Matching stale live/retained/claim/companion state was cleared while preserving `:controls`. */
    data object Cleared : CloudConditionalStaleCleanupResult

    /** Live/retained state no longer matched `(expectedLeaseId, expectedTurnClock)`; nothing mutated. */
    data object NotMatched : CloudConditionalStaleCleanupResult

    /** Target entry was a protected `Cancelling` handoff; nothing mutated. */
    data object ProtectedCancelling : CloudConditionalStaleCleanupResult

    /** Companion integrity or key-type violation prevented mutation; fail-closed to §3.5 recovery. */
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : CloudConditionalStaleCleanupResult
}

/**
 * Narrow port for atomic Redis `(expectedLeaseId, expectedTurnClock)` conditional stale cleanup that
 * preserves `:controls`, `:controls_ver`, and `:admission`.
 *
 * [allowOlderCancellingClock] may be `true` ONLY when the caller has already proven `expectedTurnClock`
 * is positive and strictly smaller than PG's committed `turnClock` with `cancellingHandoffPending == false`.
 */
internal fun interface CloudConditionalStaleExecutionCleaner {
    suspend fun clearStaleExecutionIfMatching(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock?,
        allowOlderCancellingClock: Boolean,
    ): CloudConditionalStaleCleanupResult
}

/**
 * Structured outcome of §3.5 step 4 reconciliation for an existing cancelling handoff
 * (`reconcileExistingCancellingHandoff`).
 *
 * Even when [allowsScannerReVerify] is `true`, [CloudTurnRecoveryScanner] MUST always re-read fresh
 * authoritative PG and Redis evidence before admitting any candidate into
 * [CloudLiveReplacementBaseline].
 */
internal sealed interface CloudCancellingHandoffReconcileResult {
    /**
     * `true` iff this action completed or verified a safe transition that permits
     * [CloudTurnRecoveryScanner] to perform its mandatory post-action PG + Redis re-read.
     * `false` means the candidate MUST remain blocked without advancing to baseline admission.
     */
    val allowsScannerReVerify: Boolean
        get() = when (this) {
            is LiveCancellingActive,
            is SettledByInheritance,
            is LiveTakeoverInProgress,
            is AlreadyClearedInRedis,
            DiscardedPhysicallyMissing,
            -> true
            BlockedOwnerDeleting,
            BlockedAgentPhysicallyMissing,
            NotAccessible,
            is TurnClockMismatch,
            MissingCancellingEvidence,
            is InvalidCancellingEvidence,
            is ConflictingLiveTurn,
            is ConfirmationRejected,
            is CompanionCorrupted,
            is WatchdogClaimPending,
            is WatchdogHandoffRejected,
            is SettlementUnconfirmed,
            is SettlerUnavailable,
            is StateChangedDuringReconcile,
            is RunIdChanged,
            is Superseded,
            is RunIdUnbound,
            is MissingCapability,
            -> false
        }

    /** Live cancelling lease currently owns `pgStatus.turnClock` with confirmed `Issued` companion. */
    data class LiveCancellingActive(
        val leaseId: TurnLeaseId,
        val companion: LiveTurnCompanionState.Issued,
        val confirmedProvisional: Boolean,
    ) : CloudCancellingHandoffReconcileResult

    /** Priority inheritance settlement cleared the cancelling handoff for [turnClock]. */
    data class SettledByInheritance(val turnClock: TurnClock) : CloudCancellingHandoffReconcileResult

    /** A concurrent replacement lease took over this cancelling turn and currently owns it live. */
    data class LiveTakeoverInProgress(val activeLeaseId: TurnLeaseId) : CloudCancellingHandoffReconcileResult

    /**
     * Redis became cleanly absent before/during reconciliation; scanner must re-read PG and Redis
     * (if PG still holds `cancelling_handoff_pending == true`, scanner stays blocked on step 5).
     */
    data class AlreadyClearedInRedis(val observedAtMs: Long) : CloudCancellingHandoffReconcileResult

    /** Claimed entry's Agent was proven physically deleted (`PhysicalAgentSnapshot.Missing`) and discarded under claim CAS. */
    data object DiscardedPhysicallyMissing : CloudCancellingHandoffReconcileResult

    /** Physical `agents` row still exists while owner/tenant is deleting; retained state was preserved. */
    data object BlockedOwnerDeleting : CloudCancellingHandoffReconcileResult

    /** Physical `agents` row was deleted concurrently; retained state was not blindly cleared on the handoff path. */
    data object BlockedAgentPhysicallyMissing : CloudCancellingHandoffReconcileResult

    /** Caller lacked `AgentAction.Control` or tenant boundary did not match. */
    data object NotAccessible : CloudCancellingHandoffReconcileResult

    /** Fresh Redis cancelling turn clock disagreed with scanned PG `turnClock`; nothing mutated. */
    data class TurnClockMismatch(
        val expected: TurnClock,
        val actual: TurnClock?,
    ) : CloudCancellingHandoffReconcileResult

    /** Fresh Redis snapshot no longer carried `Cancelling` evidence while not cleanly absent. */
    data object MissingCancellingEvidence : CloudCancellingHandoffReconcileResult

    /** Cancelling evidence violated structural bounds (non-positive clock or parked-stop lease). */
    data class InvalidCancellingEvidence(val detail: String) : CloudCancellingHandoffReconcileResult

    /** A non-cancelling live lease coexisted with retained `Cancelling` state; fail-closed. */
    data class ConflictingLiveTurn(val liveLeaseId: TurnLeaseId) : CloudCancellingHandoffReconcileResult

    /** Standalone `confirmLiveTurnIssued` rejected `p:<k> -> i:<k>:0` under current PG/lease rules. */
    data class ConfirmationRejected(val reason: LiveTurnRejection) : CloudCancellingHandoffReconcileResult

    /** Companion integrity violation observed; [CloudTurnRecoveryGate.reportCompanionCorruption] notified. */
    data class CompanionCorrupted(val reason: LiveTurnCompanionCorruption) : CloudCancellingHandoffReconcileResult

    /** Expired cancelling turn or active Watchdog claim could not be claimed yet. */
    data class WatchdogClaimPending(val detail: String) : CloudCancellingHandoffReconcileResult

    /** Watchdog `wakeWatchdogWorkIfClaimed` lost its claim or refused handoff. */
    data class WatchdogHandoffRejected(val detail: String) : CloudCancellingHandoffReconcileResult

    /** Priority inheritance settlement remained `Unconfirmed`; PG obligation and Redis retained preserved. */
    data class SettlementUnconfirmed(val detail: String) : CloudCancellingHandoffReconcileResult

    /** Priority inheritance settler cannot run on this process (for example, API-only role). */
    data class SettlerUnavailable(val detail: String) : CloudCancellingHandoffReconcileResult

    /** Concurrent competitor or state drift invalidated the expected `(clock, lease)` preconditions. */
    data class StateChangedDuringReconcile(val detail: String) : CloudCancellingHandoffReconcileResult

    /** Redis `INFO server` `run_id` changed before or during reconciliation. */
    data class RunIdChanged(
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId,
    ) : CloudCancellingHandoffReconcileResult

    /** Recovery attempt was superseded or gate left `Recovering`. */
    data class Superseded(val currentAttempt: CloudRecoveryAttempt?) : CloudCancellingHandoffReconcileResult

    /** Active attempt had no bound `targetRunId`. */
    data class RunIdUnbound(val attempt: CloudRecoveryAttempt) : CloudCancellingHandoffReconcileResult

    /** Required lower-layer atomic capability was not wired; recovery stays blocked. */
    data class MissingCapability(
        val capability: CloudRecoveryActionCapability,
        val detail: String,
    ) : CloudCancellingHandoffReconcileResult
}

/**
 * Structured outcome of §3.5 step 4 conditional reconciliation for physically deleted agents,
 * orphaned unclosed PG non-cancelling turns, and expired/older-clock stale Redis state
 * (`reconcileDeletedOrStaleExecution`).
 *
 * Even when [allowsScannerReVerify] is `true`, [CloudTurnRecoveryScanner] MUST always re-read fresh
 * authoritative PG and Redis evidence before accepting any candidate into
 * [CloudLiveReplacementBaseline].
 */
internal sealed interface CloudStaleExecutionReconcileResult {
    /**
     * `true` iff this action completed or verified a safe transition that permits
     * [CloudTurnRecoveryScanner] to perform its mandatory post-action PG + Redis re-read.
     * `false` means the candidate MUST remain blocked without advancing to baseline admission.
     */
    val allowsScannerReVerify: Boolean
        get() = when (this) {
            is AlreadyClean,
            ClearedPhysicallyDeletedAgent,
            is SealedOrphanedPgTurn,
            is ReconciledByWatchdog,
            is ClearedStaleRedisExecution,
            -> true
            BlockedOwnerDeleting,
            BlockedAgentStillExists,
            BlockedAgentPhysicallyMissing,
            is BlockedCancellingHandoffProtected,
            is BlockedLiveLeaseStillActive,
            is BlockedRedisAheadOfPg,
            is BlockedTurnClockMismatch,
            NotAccessible,
            is CompanionCorrupted,
            is WatchdogClaimPending,
            is WatchdogClaimLost,
            is StateChangedDuringReconcile,
            is RunIdChanged,
            is Superseded,
            is RunIdUnbound,
            is MissingCapability,
            -> false
        }

    /** Candidate was already cleanly absent in Redis and closed in PG. */
    data class AlreadyClean(val observedAtMs: Long) : CloudStaleExecutionReconcileResult

    /** Primary-DB `PhysicalAgentSnapshot.Missing` was proven and deleted Agent Redis work was cleared. */
    data object ClearedPhysicallyDeletedAgent : CloudStaleExecutionReconcileResult

    /** Orphaned unclosed non-cancelling PG turn (`turnOpen == true`, empty Redis) was pre-sealed by exact clock. */
    data class SealedOrphanedPgTurn(
        val turnClock: TurnClock,
        val settlement: AgentTurnSettlement,
    ) : CloudStaleExecutionReconcileResult

    /** Stale non-cancelling retained/claim state was reconciled via Watchdog claim CAS (plus optional PG seal). */
    data class ReconciledByWatchdog(
        val leaseId: TurnLeaseId?,
        val turnClock: TurnClock?,
        val woken: Boolean,
        val alsoSealedPgTurn: TurnClock? = null,
    ) : CloudStaleExecutionReconcileResult

    /** Stale Redis execution was cleared by exact `(leaseId, turnClock)` atomic CAS (plus optional PG seal). */
    data class ClearedStaleRedisExecution(
        val leaseId: TurnLeaseId,
        val turnClock: TurnClock?,
        val alsoSealedPgTurn: TurnClock? = null,
    ) : CloudStaleExecutionReconcileResult

    /** Physical `agents` row still exists while owner/tenant is deleting; NOT a physical deletion. */
    data object BlockedOwnerDeleting : CloudStaleExecutionReconcileResult

    /** Candidate arrived as `AbsentOrDeleted`, but primary DB proved an active physical `agents` row still exists. */
    data object BlockedAgentStillExists : CloudStaleExecutionReconcileResult

    /** Candidate arrived as `Present`, but primary DB showed `PhysicalAgentSnapshot.Missing` concurrently. */
    data object BlockedAgentPhysicallyMissing : CloudStaleExecutionReconcileResult

    /** Valid or protected cancelling handoff evidence detected; stale cleanup refused to touch it. */
    data class BlockedCancellingHandoffProtected(val detail: String) : CloudStaleExecutionReconcileResult

    /** An unexpired non-stale live lease still owns this Agent; stale cleanup refused to evict it. */
    data class BlockedLiveLeaseStillActive(
        val leaseId: TurnLeaseId,
        val turnClock: TurnClock?,
    ) : CloudStaleExecutionReconcileResult

    /** Fresh Redis clock is ahead of scanned PG `turnClock`; stale cleanup refused to delete newer work. */
    data class BlockedRedisAheadOfPg(
        val pgTurnClock: TurnClock,
        val redisTurnClock: TurnClock,
    ) : CloudStaleExecutionReconcileResult

    /** PG `turn_clock` drifted from scanned `pgStatus.turnClock`; no turn was closed. */
    data class BlockedTurnClockMismatch(val expected: TurnClock) : CloudStaleExecutionReconcileResult

    /** Caller lacked `AgentAction.Control`, crossed tenant boundaries, or called deleted cleanup with user context. */
    data object NotAccessible : CloudStaleExecutionReconcileResult

    /** Companion integrity violation observed; [CloudTurnRecoveryGate.reportCompanionCorruption] notified. */
    data class CompanionCorrupted(val reason: LiveTurnCompanionCorruption) : CloudStaleExecutionReconcileResult

    /** Target Watchdog entry could not be claimed (unexpired lease/claim or concurrent holder). */
    data class WatchdogClaimPending(val detail: String) : CloudStaleExecutionReconcileResult

    /** Claimed Watchdog entry lost its CAS during `wakeWatchdogWorkIfClaimed` / `removeWatchdogIfClaimed`. */
    data class WatchdogClaimLost(val detail: String) : CloudStaleExecutionReconcileResult

    /** Concurrent competitor changed the observed `(clock, lease)` or state before atomic action ran. */
    data class StateChangedDuringReconcile(val detail: String) : CloudStaleExecutionReconcileResult

    /** Redis `INFO server` `run_id` changed before or during reconciliation. */
    data class RunIdChanged(
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId,
    ) : CloudStaleExecutionReconcileResult

    /** Recovery attempt was superseded or gate left `Recovering`. */
    data class Superseded(val currentAttempt: CloudRecoveryAttempt?) : CloudStaleExecutionReconcileResult

    /** Active attempt had no bound `targetRunId`. */
    data class RunIdUnbound(val attempt: CloudRecoveryAttempt) : CloudStaleExecutionReconcileResult

    /** Required lower-layer atomic capability was not wired; recovery stays blocked. */
    data class MissingCapability(
        val capability: CloudRecoveryActionCapability,
        val detail: String,
    ) : CloudStaleExecutionReconcileResult
}

/**
 * Fail-closed exception raised by [CloudTurnRecoveryActions]'s `Unit`-returning
 * [CloudTurnRecoveryScanOperations] adapters whenever a reconciliation action did not reach a
 * safe re-verifiable state (for example `OwnerDeleting`, unauthorized caller, unconfirmed settlement,
 * clock/lease drift, companion corruption, run-id change, or missing lower-layer atomic capability).
 *
 * [CloudTurnRecoveryScanner.runActionAndReVerify] catches this exception as
 * [CloudRecoveryScanIssue.ActionFailed] and keeps [agentId] in `unresolvedBlockingAgentIds` so the
 * recovery gate never reopens on insufficient evidence.
 */
internal class CloudTurnRecoveryActionBlockedException(
    val agentId: AgentId,
    val action: String,
    val outcome: Any,
    message: String = "Recovery action '$action' blocked for agent ${agentId.value}: $outcome",
) : IllegalStateException(message)

/**
 * Production conditional-action coordinator fulfilling the two §3.5 step 4 action ports of
 * [CloudTurnRecoveryScanOperations]:
 * - [reconcileExistingCancellingHandoff]
 * - [reconcileDeletedOrStaleExecution]
 *
 * Invariants enforced across every path:
 * - Never writes business history commits directly and never fabricates `Idle` from `owner == null`
 *   or `turn_status = 'parked'`.
 * - Never treats `PhysicalAgentSnapshot.OwnerDeleting`, unauthorized access, or unobserved PG rows
 *   as physical deletion; only primary-DB [PhysicalAgentSnapshot.Missing] authorizes
 *   [RedisTurnStoreHandle.clearDeletedAgentWork] or [RedisTurnStoreHandle.discardWatchdogWorkIfClaimed].
 * - Reuses real compiled production primitives: [RedisTurnStoreHandle.confirmLiveTurnIssued],
 *   [RedisTurnStoreHandle.inspectLiveTurnObservation], [RedisTurnStoreHandle.readServerRunId],
 *   [RedisTurnStoreHandle.clearDeletedAgentWork], [RedisTurnStoreHandle.wakeWatchdogWorkIfClaimed],
 *   [RedisTurnStoreHandle.removeWatchdogIfClaimed], [RedisTurnStoreHandle.discardWatchdogWorkIfClaimed],
 *   [PostgresDatabase.physicalAgentSnapshot], [PostgresDatabase.reviewAgentTarget],
 *   [PostgresDatabase.settleAgentStopWithHead], and
 *   [inspectClaimedPostgresAgentSnapshot].
 * - Fences every mutation by active [CloudRecoveryAttempt], Redis `run_id`, and exact `(clock, lease)`.
 * - Fails closed when required atomic primitives ([CloudTargetedWatchdogClaimPort],
 *   [CloudPriorityCancellingHandoffSettler], [CloudConditionalStaleExecutionCleaner]) are unavailable.
 */
internal class CloudTurnRecoveryActions(
    private val gate: CloudTurnRecoveryGate,
    private val database: PostgresDatabase,
    private val turnStore: RedisTurnStoreHandle,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
    private val onWatchdogSettled: (suspend (AgentId, TurnLeaseId?) -> Unit)? = null,
    private val targetedWatchdogClaim: CloudTargetedWatchdogClaimPort? = null,
    private val cancellingHandoffSettler: CloudPriorityCancellingHandoffSettler? = null,
    private val conditionalStaleCleaner: CloudConditionalStaleExecutionCleaner? = null,
) {
    /**
     * Exact consumer adapter for [CloudTurnRecoveryScanOperations.reconcileExistingCancellingHandoff].
     *
     * Returns normally ONLY when [CloudCancellingHandoffReconcileResult.allowsScannerReVerify] is
     * `true` so the scanner performs its mandatory post-action PG + Redis re-read. Throws
     * [CloudTurnRecoveryActionBlockedException] on every blocked, unconfirmed, or missing-capability
     * outcome so recovery stays fail-closed.
     */
    suspend fun reconcileExistingCancellingHandoff(
        agentId: AgentId,
        pgStatus: TurnHandoffStatus,
        tenantId: TenantId?,
        observation: LiveTurnObservationSnapshot,
    ) {
        val result = reconcileExistingCancellingHandoffDetailed(
            agentId = agentId,
            pgStatus = pgStatus,
            tenantId = tenantId,
            observation = observation,
        )
        if (!result.allowsScannerReVerify) {
            throw CloudTurnRecoveryActionBlockedException(
                agentId = agentId,
                action = "reconcileExistingCancellingHandoff",
                outcome = result,
            )
        }
    }

    /**
     * Exact consumer adapter for [CloudTurnRecoveryScanOperations.reconcileDeletedOrStaleExecution].
     *
     * Returns normally ONLY when [CloudStaleExecutionReconcileResult.allowsScannerReVerify] is
     * `true` so the scanner performs its mandatory post-action PG + Redis re-read. Throws
     * [CloudTurnRecoveryActionBlockedException] on every blocked, protected, or missing-capability
     * outcome so recovery stays fail-closed.
     */
    suspend fun reconcileDeletedOrStaleExecution(
        agentId: AgentId,
        pgLookup: CloudRecoveryPgTurnLookup,
        observation: LiveTurnObservationSnapshot,
    ) {
        val result = reconcileDeletedOrStaleExecutionDetailed(
            agentId = agentId,
            pgLookup = pgLookup,
            observation = observation,
        )
        if (!result.allowsScannerReVerify) {
            throw CloudTurnRecoveryActionBlockedException(
                agentId = agentId,
                action = "reconcileDeletedOrStaleExecution",
                outcome = result,
            )
        }
    }

    /**
     * Executes §3.5 step 4 priority reconciliation for an existing cancelling handoff observed in
     * PG/Redis (`p:<k>` or `i:<k>:s` in `Cancelling` phase) and returns its structured disposition.
     */
    suspend fun reconcileExistingCancellingHandoffDetailed(
        agentId: AgentId,
        pgStatus: TurnHandoffStatus,
        tenantId: TenantId?,
        observation: LiveTurnObservationSnapshot,
        attempt: CloudRecoveryAttempt? = null,
    ): CloudCancellingHandoffReconcileResult {
        currentCoroutineContext().ensureActive()
        val activeAttempt = resolveActiveAttempt(attempt)
            ?: return CloudCancellingHandoffReconcileResult.Superseded(currentActiveRecoveryAttemptOrNull(gate))
        val expectedRunId = activeAttempt.targetRunId
            ?: return CloudCancellingHandoffReconcileResult.RunIdUnbound(activeAttempt)
        val initialCheck = observation.companionCheck
        if (initialCheck is LiveTurnCompanionCheck.Corrupted) {
            gate.reportCompanionCorruption(initialCheck.reason, agentId)
            return CloudCancellingHandoffReconcileResult.CompanionCorrupted(initialCheck.reason)
        }
        if (pgStatus.turnClock.value <= 0L) {
            return CloudCancellingHandoffReconcileResult.InvalidCancellingEvidence(
                "Cancelling handoff reconciliation requires positive PG turnClock, got ${pgStatus.turnClock.value}.",
            )
        }
        val caller = currentUserOrNull()
        if (caller != null) {
            if (tenantId != null && caller.tenantId != tenantId) {
                return CloudCancellingHandoffReconcileResult.NotAccessible
            }
            val decision = database.reviewAgentTarget(agentId, AgentAction.Control)
            if (decision !is AgentAccessDecision.Allowed) {
                return CloudCancellingHandoffReconcileResult.NotAccessible
            }
        }
        verifyRunGeneration(activeAttempt, expectedRunId)?.let { return it.toCancellingResult() }

        val owner = when (val physical = database.physicalAgentSnapshot(agentId, dispatcher)) {
            PhysicalAgentSnapshot.Missing ->
                return CloudCancellingHandoffReconcileResult.BlockedAgentPhysicallyMissing
            PhysicalAgentSnapshot.OwnerDeleting ->
                return CloudCancellingHandoffReconcileResult.BlockedOwnerDeleting
            is PhysicalAgentSnapshot.Active -> physical.owner
        }
        if ((tenantId != null && owner.tenantId != tenantId) || (caller != null && owner.tenantId != caller.tenantId)) {
            return CloudCancellingHandoffReconcileResult.NotAccessible
        }

        val fresh = inspectFreshRedis(agentId, activeAttempt, expectedRunId)
        val freshSnapshot = when (fresh) {
            is FreshRedisProbe.Ok -> fresh.snapshot
            is FreshRedisProbe.Corrupted ->
                return CloudCancellingHandoffReconcileResult.CompanionCorrupted(fresh.reason)
            is FreshRedisProbe.RunIdChanged ->
                return CloudCancellingHandoffReconcileResult.RunIdChanged(expectedRunId, fresh.observedRunId)
            is FreshRedisProbe.Superseded ->
                return CloudCancellingHandoffReconcileResult.Superseded(fresh.currentAttempt)
        }
        if (freshSnapshot.isCleanlyAbsentForRecovery()) {
            return CloudCancellingHandoffReconcileResult.AlreadyClearedInRedis(freshSnapshot.observedAtMs)
        }

        val confirmedState = validateAndConfirmCancellingSnapshot(
            agentId = agentId,
            pgStatus = pgStatus,
            snapshot = freshSnapshot,
            attempt = activeAttempt,
            expectedRunId = expectedRunId,
        )
        val current = when (confirmedState) {
            is ConfirmedCancellingState.Ready -> confirmedState
            is ConfirmedCancellingState.Done -> return confirmedState.result
        }

        if (current.isLiveLease) {
            return CloudCancellingHandoffReconcileResult.LiveCancellingActive(
                leaseId = current.cancellingTurn.leaseId,
                companion = current.issuedCompanion,
                confirmedProvisional = current.confirmedProvisional,
            )
        }

        var currentRetained = current.cancellingTurn
        var watchdogHandoffAttempted = false
        if (current.hasActiveClaim || pgStatus.turnOpen) {
            watchdogHandoffAttempted = true
            when (
                val handoff = handoffExpiredCancellingViaWatchdog(
                    agentId = agentId,
                    owner = owner,
                    pgStatus = pgStatus,
                    retained = currentRetained,
                    attempt = activeAttempt,
                    expectedRunId = expectedRunId,
                )
            ) {
                is CancellingWatchdogHandoff.HandedOff -> currentRetained = handoff.retained
                is CancellingWatchdogHandoff.Finished -> return handoff.result
            }
        }

        val settler = cancellingHandoffSettler
            ?: return CloudCancellingHandoffReconcileResult.MissingCapability(
                capability = CloudRecoveryActionCapability.PriorityCancellingHandoffSettler,
                detail = "Cannot settle retained cancelling handoff for agent ${agentId.value} " +
                    "(turnClock=${pgStatus.turnClock.value}, leaseId=${currentRetained.leaseId.value}) " +
                    "without a cancelling-takeover-only settlement port; raw drainControls() is unsafe " +
                    "while recovery admission is closed.",
            )

        return runPriorityCancellingSettler(
            settler = settler,
            agentId = agentId,
            owner = owner,
            pgStatus = pgStatus,
            retained = currentRetained,
            attempt = activeAttempt,
            expectedRunId = expectedRunId,
            allowWatchdogRetry = !watchdogHandoffAttempted,
        )
    }

    /**
     * Executes §3.5 step 4 conditional cleanup for physically deleted agents still present in Redis,
     * orphaned unclosed non-cancelling PG turns (`turnOpen == true` with empty Redis), or
     * expired/older-clock stale non-cancelling Redis retained/claim state.
     */
    suspend fun reconcileDeletedOrStaleExecutionDetailed(
        agentId: AgentId,
        pgLookup: CloudRecoveryPgTurnLookup,
        observation: LiveTurnObservationSnapshot,
        attempt: CloudRecoveryAttempt? = null,
    ): CloudStaleExecutionReconcileResult {
        currentCoroutineContext().ensureActive()
        val activeAttempt = resolveActiveAttempt(attempt)
            ?: return CloudStaleExecutionReconcileResult.Superseded(currentActiveRecoveryAttemptOrNull(gate))
        val expectedRunId = activeAttempt.targetRunId
            ?: return CloudStaleExecutionReconcileResult.RunIdUnbound(activeAttempt)
        val initialCheck = observation.companionCheck
        if (initialCheck is LiveTurnCompanionCheck.Corrupted) {
            gate.reportCompanionCorruption(initialCheck.reason, agentId)
            return CloudStaleExecutionReconcileResult.CompanionCorrupted(initialCheck.reason)
        }
        return when (pgLookup) {
            CloudRecoveryPgTurnLookup.AbsentOrDeleted ->
                reconcilePhysicallyDeletedAgent(
                    agentId = agentId,
                    attempt = activeAttempt,
                    expectedRunId = expectedRunId,
                )
            is CloudRecoveryPgTurnLookup.Present ->
                reconcilePresentAgentStaleExecution(
                    agentId = agentId,
                    present = pgLookup,
                    initialObservation = observation,
                    attempt = activeAttempt,
                    expectedRunId = expectedRunId,
                )
        }
    }

    private suspend fun reconcilePhysicallyDeletedAgent(
        agentId: AgentId,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudStaleExecutionReconcileResult {
        // Physical deletion cleanup bypasses tenant RLS via physicalAgentSnapshot; only system
        // recovery (no tenant-scoped user principal) is authorized to invoke it.
        if (currentUserOrNull() != null) {
            return CloudStaleExecutionReconcileResult.NotAccessible
        }
        val fresh = inspectFreshRedis(agentId, attempt, expectedRunId)
        val freshSnapshot = when (fresh) {
            is FreshRedisProbe.Ok -> fresh.snapshot
            is FreshRedisProbe.Corrupted ->
                return CloudStaleExecutionReconcileResult.CompanionCorrupted(fresh.reason)
            is FreshRedisProbe.RunIdChanged ->
                return CloudStaleExecutionReconcileResult.RunIdChanged(expectedRunId, fresh.observedRunId)
            is FreshRedisProbe.Superseded ->
                return CloudStaleExecutionReconcileResult.Superseded(fresh.currentAttempt)
        }
        if (freshSnapshot.isCleanlyAbsentForRecovery()) {
            return CloudStaleExecutionReconcileResult.AlreadyClean(freshSnapshot.observedAtMs)
        }
        // Independent primary-DB physical absence proof: OwnerDeleting or Active MUST NOT clear Redis.
        when (database.physicalAgentSnapshot(agentId, dispatcher)) {
            PhysicalAgentSnapshot.Missing -> Unit
            PhysicalAgentSnapshot.OwnerDeleting ->
                return CloudStaleExecutionReconcileResult.BlockedOwnerDeleting
            is PhysicalAgentSnapshot.Active ->
                return CloudStaleExecutionReconcileResult.BlockedAgentStillExists
        }
        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
        try {
            turnStore.clearDeletedAgentWork(agentId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (corrupted: TurnCompanionCorruptedException) {
            gate.reportCompanionCorruption(corrupted.reason, agentId)
            return CloudStaleExecutionReconcileResult.CompanionCorrupted(corrupted.reason)
        }
        return CloudStaleExecutionReconcileResult.ClearedPhysicallyDeletedAgent
    }

    private suspend fun reconcilePresentAgentStaleExecution(
        agentId: AgentId,
        present: CloudRecoveryPgTurnLookup.Present,
        initialObservation: LiveTurnObservationSnapshot,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudStaleExecutionReconcileResult {
        val pgStatus = present.status
        val tenantId = present.tenantId
        if (pgStatus.cancellingHandoffPending) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "PG cancelling_handoff_pending is true for agent ${agentId.value} turnClock=${pgStatus.turnClock.value}.",
            )
        }
        val caller = currentUserOrNull()
        if (caller != null) {
            if (tenantId != null && caller.tenantId != tenantId) {
                return CloudStaleExecutionReconcileResult.NotAccessible
            }
            val decision = database.reviewAgentTarget(agentId, AgentAction.Control)
            if (decision !is AgentAccessDecision.Allowed) {
                return CloudStaleExecutionReconcileResult.NotAccessible
            }
        }
        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }

        val owner = when (val physical = database.physicalAgentSnapshot(agentId, dispatcher)) {
            PhysicalAgentSnapshot.Missing ->
                return CloudStaleExecutionReconcileResult.BlockedAgentPhysicallyMissing
            PhysicalAgentSnapshot.OwnerDeleting ->
                return CloudStaleExecutionReconcileResult.BlockedOwnerDeleting
            is PhysicalAgentSnapshot.Active -> physical.owner
        }
        if ((tenantId != null && owner.tenantId != tenantId) || (caller != null && owner.tenantId != caller.tenantId)) {
            return CloudStaleExecutionReconcileResult.NotAccessible
        }

        val fresh = inspectFreshRedis(agentId, attempt, expectedRunId)
        val freshSnapshot = when (fresh) {
            is FreshRedisProbe.Ok -> fresh.snapshot
            is FreshRedisProbe.Corrupted ->
                return CloudStaleExecutionReconcileResult.CompanionCorrupted(fresh.reason)
            is FreshRedisProbe.RunIdChanged ->
                return CloudStaleExecutionReconcileResult.RunIdChanged(expectedRunId, fresh.observedRunId)
            is FreshRedisProbe.Superseded ->
                return CloudStaleExecutionReconcileResult.Superseded(fresh.currentAttempt)
        }

        if (freshSnapshot.isCleanlyAbsentForRecovery()) {
            if (!pgStatus.turnOpen) {
                return CloudStaleExecutionReconcileResult.AlreadyClean(freshSnapshot.observedAtMs)
            }
            return sealOrphanedPgTurn(
                agentId = agentId,
                owner = owner,
                pgStatus = pgStatus,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
        }

        val liveTurn = freshSnapshot.observation.liveTurn
        val liveDeadlineMs = freshSnapshot.observation.liveLeaseDeadlineMs
        val retained = freshSnapshot.observation.retainedState
        val observedAtMs = freshSnapshot.observedAtMs

        if ((liveTurn != null && isProtectedCancellingForPg(liveTurn, pgStatus.turnClock)) ||
            (retained != null && isProtectedCancellingForPg(retained, pgStatus.turnClock))
        ) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "Redis carries current/unbound/newer Cancelling state for agent ${agentId.value}; stale cleanup refused.",
            )
        }

        val liveClock = liveTurn?.turnClock
        if (liveClock != null && liveClock.value > pgStatus.turnClock.value) {
            return CloudStaleExecutionReconcileResult.BlockedRedisAheadOfPg(pgStatus.turnClock, liveClock)
        }
        val retainedClock = retained?.turnClock
        if (retainedClock != null && retainedClock.value > pgStatus.turnClock.value) {
            return CloudStaleExecutionReconcileResult.BlockedRedisAheadOfPg(pgStatus.turnClock, retainedClock)
        }

        // Enforce exact (lease, clock) continuity against the scanned observation so stale cleanup
        // never targets a replacement lease created by a concurrent competitor.
        val scannedTurn = initialObservation.observation.liveTurn ?: initialObservation.observation.retainedState
        val currentTurn = liveTurn ?: retained
        if (scannedTurn != null && currentTurn != null &&
            (scannedTurn.leaseId != currentTurn.leaseId || scannedTurn.turnClock != currentTurn.turnClock)
        ) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Redis turn changed from (lease=${scannedTurn.leaseId.value}, clock=${scannedTurn.turnClock?.value}) " +
                    "to (lease=${currentTurn.leaseId.value}, clock=${currentTurn.turnClock?.value}).",
            )
        }
        if (scannedTurn == null && currentTurn != null) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "A turn (lease=${currentTurn.leaseId.value}, clock=${currentTurn.turnClock?.value}) appeared after scan.",
            )
        }
        if (scannedTurn != null && currentTurn == null) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Scanned turn (lease=${scannedTurn.leaseId.value}, clock=${scannedTurn.turnClock?.value}) " +
                    "disappeared while residual claim state remained.",
            )
        }

        // Case 1: Live lease exists in Redis.
        if (liveTurn != null && liveDeadlineMs != null && liveDeadlineMs > observedAtMs) {
            if (liveTurn.leaseId.isParkedStopLease() ||
                liveClock == null ||
                (liveClock == pgStatus.turnClock && pgStatus.turnOpen)
            ) {
                return CloudStaleExecutionReconcileResult.BlockedLiveLeaseStillActive(
                    leaseId = liveTurn.leaseId,
                    turnClock = liveClock,
                )
            }
            val isOlderClock = liveClock.value < pgStatus.turnClock.value
            val allowOlderCancelling = isOlderClock && liveTurn.phase is TurnPhase.Cancelling
            return clearStaleExecutionConditionally(
                agentId = agentId,
                owner = owner,
                pgStatus = pgStatus,
                expectedLeaseId = liveTurn.leaseId,
                expectedTurnClock = liveClock,
                allowOlderCancellingClock = allowOlderCancelling,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
        }

        val targetRetained = retained ?: liveTurn

        // Case 2: Older-clock retained Cancelling entry (k_redis < k_pg, !cancellingHandoffPending).
        // Watchdog's wake/remove scripts intentionally refuse to delete `phase == cancelling`, so
        // only an atomic (clock, lease) stale cleaner may clear an older-clock snapshot residue.
        if (targetRetained != null && targetRetained.phase is TurnPhase.Cancelling) {
            val clock = targetRetained.turnClock
            if (clock == null || clock.value <= 0L || clock.value >= pgStatus.turnClock.value) {
                return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                    "Refusing to clear non-older retained Cancelling state (turnClock=${clock?.value}).",
                )
            }
            return clearStaleExecutionConditionally(
                agentId = agentId,
                owner = owner,
                pgStatus = pgStatus,
                expectedLeaseId = targetRetained.leaseId,
                expectedTurnClock = clock,
                allowOlderCancellingClock = true,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
        }

        // Case 3: Expired non-cancelling retained state or Watchdog claim-only residue.
        val staleRetained = targetRetained?.takeIf {
            val clock = it.turnClock
            clock == null || clock.value < pgStatus.turnClock.value || !pgStatus.turnOpen
        }
        val claimPort = targetedWatchdogClaim
        if (claimPort != null) {
            verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
            val claimed = claimPort.claimExpiredForAgent(
                agentId = agentId,
                expectedLeaseId = targetRetained?.leaseId,
                expectedTurnClock = targetRetained?.turnClock,
            )
            if (claimed != null) {
                return reconcileClaimedStaleWatchdogEntry(
                    expectedAgentId = agentId,
                    claimed = claimed,
                    expectedRetained = targetRetained,
                    owner = owner,
                    pgStatus = pgStatus,
                    attempt = attempt,
                    expectedRunId = expectedRunId,
                )
            }
            if (staleRetained != null && conditionalStaleCleaner != null) {
                return clearStaleExecutionConditionally(
                    agentId = agentId,
                    owner = owner,
                    pgStatus = pgStatus,
                    expectedLeaseId = staleRetained.leaseId,
                    expectedTurnClock = staleRetained.turnClock,
                    allowOlderCancellingClock = false,
                    attempt = attempt,
                    expectedRunId = expectedRunId,
                )
            }
            return CloudStaleExecutionReconcileResult.WatchdogClaimPending(
                "Expired Watchdog entry for agent ${agentId.value} was not claimable yet.",
            )
        }

        if (staleRetained != null && conditionalStaleCleaner != null) {
            return clearStaleExecutionConditionally(
                agentId = agentId,
                owner = owner,
                pgStatus = pgStatus,
                expectedLeaseId = staleRetained.leaseId,
                expectedTurnClock = staleRetained.turnClock,
                allowOlderCancellingClock = false,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
        }

        return CloudStaleExecutionReconcileResult.MissingCapability(
            capability = CloudRecoveryActionCapability.TargetedWatchdogClaim,
            detail = "Cannot reconcile stale Redis retained/claim state for agent ${agentId.value} " +
                "(leaseId=${targetRetained?.leaseId?.value}, turnClock=${targetRetained?.turnClock?.value}) " +
                "without a targeted single-agent Watchdog claim port or conditional stale cleaner.",
        )
    }

    private suspend fun reconcileClaimedStaleWatchdogEntry(
        expectedAgentId: AgentId,
        claimed: WatchdogEntry,
        expectedRetained: TurnState.Active?,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudStaleExecutionReconcileResult {
        val agentId = claimed.agentId
        if (agentId != expectedAgentId) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Claimed Watchdog entry targeted agent ${agentId.value} instead of expected ${expectedAgentId.value}.",
            )
        }
        val expired = claimed.expiredTurn
        if (expired != null && isProtectedCancellingForPg(expired, pgStatus.turnClock)) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "Claimed Watchdog entry for agent ${agentId.value} became a protected Cancelling handoff.",
            )
        }
        if (expectedRetained != null) {
            if (expired == null ||
                expired.leaseId != expectedRetained.leaseId ||
                expired.turnClock != expectedRetained.turnClock
            ) {
                return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                    "Claimed Watchdog entry disagreed with expected (lease=${expectedRetained.leaseId.value}, " +
                        "clock=${expectedRetained.turnClock?.value}).",
                )
            }
        } else if (expired != null) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Claimed Watchdog entry unexpectedly carried expiredTurn (lease=${expired.leaseId.value}).",
            )
        }
        if (expired != null && expired.phase is TurnPhase.Cancelling) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "Watchdog wake/remove cannot clear retained Cancelling state for agent ${agentId.value}.",
            )
        }

        val snapshot = withContext(userContextElement(owner)) {
            inspectClaimedPostgresAgentSnapshot(
                database = database,
                entry = claimed,
                turnStore = turnStore,
                dispatcher = dispatcher,
                onTurnSettled = onTurnSettled,
            )
        }
        notifyWatchdogSettledBestEffort(agentId, expired?.leaseId)

        // Re-verify physical existence & owner/tenant liveness in one primary-DB query so
        // OwnerDeleting (including tenant deleting_at) is never mistaken for physical deletion.
        val activeOwnerAfter = when (val postPhysical = database.physicalAgentSnapshot(agentId, dispatcher)) {
            PhysicalAgentSnapshot.Missing -> {
                verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
                val discarded = try {
                    turnStore.discardWatchdogWorkIfClaimed(claimed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (corrupted: TurnCompanionCorruptedException) {
                    gate.reportCompanionCorruption(corrupted.reason, agentId)
                    return CloudStaleExecutionReconcileResult.CompanionCorrupted(corrupted.reason)
                }
                return if (discarded) {
                    CloudStaleExecutionReconcileResult.ClearedPhysicallyDeletedAgent
                } else {
                    CloudStaleExecutionReconcileResult.BlockedAgentPhysicallyMissing
                }
            }
            PhysicalAgentSnapshot.OwnerDeleting ->
                return CloudStaleExecutionReconcileResult.BlockedOwnerDeleting
            is PhysicalAgentSnapshot.Active -> postPhysical.owner
        }
        if (snapshot == null) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Watchdog snapshot inspection returned null while physical agent ${agentId.value} remained active.",
            )
        }

        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
        val parkedStop = expired?.leaseId?.isParkedStopLease() == true
        val immediateAwait = snapshot.phase == WatchdogAgentPhase.AwaitPendingImmediate
        val resumingHandoff = !parkedStop && !snapshot.paused && snapshot.phase == WatchdogAgentPhase.Resuming
        val recovery = if (expired != null && !parkedStop &&
            !resumingHandoff && !snapshot.isError && !snapshot.paused &&
            (expired.turnClock == null || expired.turnClock == snapshot.frontier.turnClock) &&
            snapshot.phase != WatchdogAgentPhase.Parked
        ) {
            TurnControl.Resume(
                commandId = UUID.randomUUID().toString(),
                targetRevertClock = snapshot.frontier.revertClock,
                interruptedAtIndex = snapshot.frontier.mainTrackIndex,
                reason = ResumeReason.Recovery,
            )
        } else {
            null
        }
        val wakeEvenIfIdle = resumingHandoff || (recovery == null && immediateAwait)
        val woken = try {
            turnStore.wakeWatchdogWorkIfClaimed(claimed, recovery = recovery, wakeEvenIfIdle = wakeEvenIfIdle)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (corrupted: TurnCompanionCorruptedException) {
            gate.reportCompanionCorruption(corrupted.reason, agentId)
            return CloudStaleExecutionReconcileResult.CompanionCorrupted(corrupted.reason)
        }
        if (!woken) {
            if (recovery != null || wakeEvenIfIdle) {
                return CloudStaleExecutionReconcileResult.WatchdogClaimLost(
                    "wakeWatchdogWorkIfClaimed returned false for agent ${agentId.value}.",
                )
            }
            val removed = try {
                turnStore.removeWatchdogIfClaimed(claimed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (corrupted: TurnCompanionCorruptedException) {
                gate.reportCompanionCorruption(corrupted.reason, agentId)
                return CloudStaleExecutionReconcileResult.CompanionCorrupted(corrupted.reason)
            }
            if (!removed) {
                return CloudStaleExecutionReconcileResult.WatchdogClaimLost(
                    "removeWatchdogIfClaimed returned false for agent ${agentId.value}.",
                )
            }
        }

        // If PG still held an open turn for a newer clock than the cleared older/unbound Redis entry
        // (FallbackRequired), seal the orphaned PG turn only after confirming Redis is cleanly absent.
        val needsFollowupPgSeal = pgStatus.turnOpen &&
            pgStatus.turnClock.value > 0L &&
            expired?.turnClock != pgStatus.turnClock
        if (needsFollowupPgSeal) {
            val sealed = sealOrphanedPgTurn(
                agentId = agentId,
                owner = activeOwnerAfter,
                pgStatus = pgStatus,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
            return when (sealed) {
                is CloudStaleExecutionReconcileResult.SealedOrphanedPgTurn ->
                    CloudStaleExecutionReconcileResult.ReconciledByWatchdog(
                        leaseId = expired?.leaseId,
                        turnClock = expired?.turnClock,
                        woken = woken,
                        alsoSealedPgTurn = sealed.turnClock,
                    )
                else -> sealed
            }
        }

        return CloudStaleExecutionReconcileResult.ReconciledByWatchdog(
            leaseId = expired?.leaseId,
            turnClock = expired?.turnClock,
            woken = woken,
        )
    }

    private suspend fun clearStaleExecutionConditionally(
        agentId: AgentId,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        expectedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock?,
        allowOlderCancellingClock: Boolean,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudStaleExecutionReconcileResult {
        if (allowOlderCancellingClock) {
            require(
                !pgStatus.cancellingHandoffPending &&
                    expectedTurnClock != null &&
                    expectedTurnClock.value > 0L &&
                    expectedTurnClock.value < pgStatus.turnClock.value,
            ) {
                "allowOlderCancellingClock requires positive expectedTurnClock < pgStatus.turnClock with !cancellingHandoffPending."
            }
        }
        val cleaner = conditionalStaleCleaner
            ?: return CloudStaleExecutionReconcileResult.MissingCapability(
                capability = CloudRecoveryActionCapability.ConditionalStaleExecutionCleaner,
                detail = "Cannot atomically clear stale Redis execution for agent ${agentId.value} " +
                    "(leaseId=${expectedLeaseId.value}, turnClock=${expectedTurnClock?.value}, " +
                    "allowOlderCancellingClock=$allowOlderCancellingClock) without a conditional " +
                    "(clock, lease) cleaner preserving :controls.",
            )
        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
        return when (
            val cleaned = cleaner.clearStaleExecutionIfMatching(
                agentId = agentId,
                expectedLeaseId = expectedLeaseId,
                expectedTurnClock = expectedTurnClock,
                allowOlderCancellingClock = allowOlderCancellingClock,
            )
        ) {
            CloudConditionalStaleCleanupResult.Cleared -> {
                if (pgStatus.turnOpen && pgStatus.turnClock.value > 0L) {
                    val sealed = sealOrphanedPgTurn(
                        agentId = agentId,
                        owner = owner,
                        pgStatus = pgStatus,
                        attempt = attempt,
                        expectedRunId = expectedRunId,
                    )
                    when (sealed) {
                        is CloudStaleExecutionReconcileResult.SealedOrphanedPgTurn ->
                            CloudStaleExecutionReconcileResult.ClearedStaleRedisExecution(
                                leaseId = expectedLeaseId,
                                turnClock = expectedTurnClock,
                                alsoSealedPgTurn = sealed.turnClock,
                            )
                        else -> sealed
                    }
                } else {
                    CloudStaleExecutionReconcileResult.ClearedStaleRedisExecution(
                        leaseId = expectedLeaseId,
                        turnClock = expectedTurnClock,
                    )
                }
            }
            CloudConditionalStaleCleanupResult.NotMatched ->
                CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                    "Conditional stale cleanup CAS missed for agent ${agentId.value} " +
                        "(leaseId=${expectedLeaseId.value}, turnClock=${expectedTurnClock?.value}).",
                )
            CloudConditionalStaleCleanupResult.ProtectedCancelling ->
                CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                    "Conditional stale cleaner refused to delete protected Cancelling state for agent ${agentId.value}.",
                )
            is CloudConditionalStaleCleanupResult.Corrupted -> {
                gate.reportCompanionCorruption(cleaned.reason, agentId)
                CloudStaleExecutionReconcileResult.CompanionCorrupted(cleaned.reason)
            }
        }
    }

    private suspend fun sealOrphanedPgTurn(
        agentId: AgentId,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudStaleExecutionReconcileResult {
        if (pgStatus.cancellingHandoffPending) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "Cannot seal orphaned PG turn while cancelling_handoff_pending is true for agent ${agentId.value}.",
            )
        }
        if (pgStatus.turnClock.value <= 0L) {
            return CloudStaleExecutionReconcileResult.BlockedTurnClockMismatch(pgStatus.turnClock)
        }
        val fresh = inspectFreshRedis(agentId, attempt, expectedRunId)
        val freshSnapshot = when (fresh) {
            is FreshRedisProbe.Ok -> fresh.snapshot
            is FreshRedisProbe.Corrupted ->
                return CloudStaleExecutionReconcileResult.CompanionCorrupted(fresh.reason)
            is FreshRedisProbe.RunIdChanged ->
                return CloudStaleExecutionReconcileResult.RunIdChanged(expectedRunId, fresh.observedRunId)
            is FreshRedisProbe.Superseded ->
                return CloudStaleExecutionReconcileResult.Superseded(fresh.currentAttempt)
        }
        if (!freshSnapshot.isCleanlyAbsentForRecovery()) {
            return CloudStaleExecutionReconcileResult.StateChangedDuringReconcile(
                "Redis became non-empty before sealing orphaned PG turn ${pgStatus.turnClock.value} for agent ${agentId.value}.",
            )
        }
        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toStaleResult() }
        val settlement = withContext(dispatcher + userContextElement(owner)) {
            database.settleAgentStopWithHead(
                agentId = agentId,
                turnClock = pgStatus.turnClock,
                isCancelling = false,
                workBoundary = null,
            )
        }
        val settledCallback = onTurnSettled
        if (settlement.withdrawnAcpNativeAsks && settlement.updatedHead != null && settledCallback != null) {
            try {
                settledCallback(agentId, settlement)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                serverLogger.warn(failure) {
                    "Failed to publish ACP ask withdrawal after sealing orphaned turn agent=${agentId.value} turn=${pgStatus.turnClock.value}."
                }
            }
        }
        if (settlement.cancellingHandoffPending) {
            return CloudStaleExecutionReconcileResult.BlockedCancellingHandoffProtected(
                "PG preserved cancelling_handoff_pending=true while sealing agent ${agentId.value} turn=${pgStatus.turnClock.value}.",
            )
        }
        if (settlement.handoffDecision == PreSealHandoffDecision.IgnoreClockMismatch) {
            return CloudStaleExecutionReconcileResult.BlockedTurnClockMismatch(pgStatus.turnClock)
        }
        return CloudStaleExecutionReconcileResult.SealedOrphanedPgTurn(
            turnClock = pgStatus.turnClock,
            settlement = settlement,
        )
    }

    private suspend fun validateAndConfirmCancellingSnapshot(
        agentId: AgentId,
        pgStatus: TurnHandoffStatus,
        snapshot: LiveTurnObservationSnapshot,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): ConfirmedCancellingState {
        val liveTurn = snapshot.observation.liveTurn
        val liveDeadlineMs = snapshot.observation.liveLeaseDeadlineMs
        val retained = snapshot.observation.retainedState
        val liveCancelling = liveTurn?.takeIf { it.phase is TurnPhase.Cancelling }
        val retainedCancelling = retained?.takeIf { it.phase is TurnPhase.Cancelling }
        if (liveTurn != null && liveCancelling == null) {
            return ConfirmedCancellingState.Done(
                CloudCancellingHandoffReconcileResult.ConflictingLiveTurn(liveTurn.leaseId),
            )
        }
        val chosen = liveCancelling ?: retainedCancelling
            ?: return ConfirmedCancellingState.Done(CloudCancellingHandoffReconcileResult.MissingCancellingEvidence)
        if (chosen.leaseId.isParkedStopLease()) {
            return ConfirmedCancellingState.Done(
                CloudCancellingHandoffReconcileResult.InvalidCancellingEvidence(
                    "Parked-stop lease ${chosen.leaseId.value} cannot own a cancelling handoff.",
                ),
            )
        }
        if (chosen.turnClock != pgStatus.turnClock) {
            return ConfirmedCancellingState.Done(
                CloudCancellingHandoffReconcileResult.TurnClockMismatch(
                    expected = pgStatus.turnClock,
                    actual = chosen.turnClock,
                ),
            )
        }
        val companion = when (val check = snapshot.companionCheck) {
            is LiveTurnCompanionCheck.Valid -> check.companion
            is LiveTurnCompanionCheck.Corrupted -> {
                gate.reportCompanionCorruption(check.reason, agentId)
                return ConfirmedCancellingState.Done(
                    CloudCancellingHandoffReconcileResult.CompanionCorrupted(check.reason),
                )
            }
            LiveTurnCompanionCheck.Absent ->
                return ConfirmedCancellingState.Done(
                    CloudCancellingHandoffReconcileResult.InvalidCancellingEvidence(
                        "Bound cancelling turn ${pgStatus.turnClock.value} lacked a valid companion entry.",
                    ),
                )
        }
        var confirmedProvisional = false
        val issuedCompanion = when (companion) {
            is LiveTurnCompanionState.Issued -> companion
            is LiveTurnCompanionState.Provisional -> {
                verifyRunGeneration(attempt, expectedRunId)?.let {
                    return ConfirmedCancellingState.Done(it.toCancellingResult())
                }
                when (
                    val confirmed = turnStore.confirmLiveTurnIssued(
                        agentId = agentId,
                        pg = pgStatus.toCommittedPgTurn(),
                        expectedLeaseId = chosen.leaseId,
                    )
                ) {
                    is LiveTurnConfirmResult.Confirmed -> {
                        confirmedProvisional = true
                        confirmed.companion
                    }
                    is LiveTurnConfirmResult.AlreadyIssued -> confirmed.companion
                    LiveTurnConfirmResult.NotFound ->
                        return ConfirmedCancellingState.Done(
                            CloudCancellingHandoffReconcileResult.StateChangedDuringReconcile(
                                "Cancelling turn disappeared before confirmLiveTurnIssued completed.",
                            ),
                        )
                    is LiveTurnConfirmResult.Rejected ->
                        return ConfirmedCancellingState.Done(
                            CloudCancellingHandoffReconcileResult.ConfirmationRejected(confirmed.reason),
                        )
                    is LiveTurnConfirmResult.Corrupted -> {
                        gate.reportCompanionCorruption(confirmed.reason, agentId)
                        return ConfirmedCancellingState.Done(
                            CloudCancellingHandoffReconcileResult.CompanionCorrupted(confirmed.reason),
                        )
                    }
                }
            }
        }
        val isLiveLease = liveCancelling != null &&
            liveDeadlineMs != null &&
            liveDeadlineMs > snapshot.observedAtMs
        return ConfirmedCancellingState.Ready(
            cancellingTurn = chosen,
            issuedCompanion = issuedCompanion,
            confirmedProvisional = confirmedProvisional,
            isLiveLease = isLiveLease,
            hasActiveClaim = snapshot.observation.hasActiveClaim,
        )
    }

    private suspend fun handoffExpiredCancellingViaWatchdog(
        agentId: AgentId,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        retained: TurnState.Active,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CancellingWatchdogHandoff {
        val claimPort = targetedWatchdogClaim
            ?: return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.MissingCapability(
                    capability = CloudRecoveryActionCapability.TargetedWatchdogClaim,
                    detail = "Retained cancelling handoff for agent ${agentId.value} " +
                        "(turnClock=${pgStatus.turnClock.value}, leaseId=${retained.leaseId.value}) " +
                        "requires a targeted Watchdog claim before inheritance takeover.",
                ),
            )
        verifyRunGeneration(attempt, expectedRunId)?.let {
            return CancellingWatchdogHandoff.Finished(it.toCancellingResult())
        }
        val claimed = claimPort.claimExpiredForAgent(
            agentId = agentId,
            expectedLeaseId = retained.leaseId,
            expectedTurnClock = pgStatus.turnClock,
        ) ?: return CancellingWatchdogHandoff.Finished(
            CloudCancellingHandoffReconcileResult.WatchdogClaimPending(
                "Watchdog entry for cancelling agent ${agentId.value} is not claimable yet.",
            ),
        )
        val expired = claimed.expiredTurn
        if (claimed.agentId != agentId ||
            expired == null ||
            expired.phase !is TurnPhase.Cancelling ||
            expired.leaseId != retained.leaseId ||
            expired.turnClock != pgStatus.turnClock
        ) {
            return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.StateChangedDuringReconcile(
                    "Claimed Watchdog entry for agent ${agentId.value} did not match retained cancelling " +
                        "(leaseId=${retained.leaseId.value}, turnClock=${pgStatus.turnClock.value}).",
                ),
            )
        }
        val snapshot = withContext(userContextElement(owner)) {
            inspectClaimedPostgresAgentSnapshot(
                database = database,
                entry = claimed,
                turnStore = turnStore,
                dispatcher = dispatcher,
                onTurnSettled = onTurnSettled,
            )
        }
        notifyWatchdogSettledBestEffort(agentId, expired.leaseId)
        // Re-verify physical existence & owner/tenant liveness in one primary-DB query so
        // OwnerDeleting (including tenant deleting_at) is never mistaken for physical deletion.
        when (database.physicalAgentSnapshot(agentId, dispatcher)) {
            PhysicalAgentSnapshot.Missing -> {
                verifyRunGeneration(attempt, expectedRunId)?.let {
                    return CancellingWatchdogHandoff.Finished(it.toCancellingResult())
                }
                val discarded = try {
                    turnStore.discardWatchdogWorkIfClaimed(claimed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (corrupted: TurnCompanionCorruptedException) {
                    gate.reportCompanionCorruption(corrupted.reason, agentId)
                    return CancellingWatchdogHandoff.Finished(
                        CloudCancellingHandoffReconcileResult.CompanionCorrupted(corrupted.reason),
                    )
                }
                return CancellingWatchdogHandoff.Finished(
                    if (discarded) {
                        CloudCancellingHandoffReconcileResult.DiscardedPhysicallyMissing
                    } else {
                        CloudCancellingHandoffReconcileResult.BlockedAgentPhysicallyMissing
                    },
                )
            }
            PhysicalAgentSnapshot.OwnerDeleting ->
                return CancellingWatchdogHandoff.Finished(CloudCancellingHandoffReconcileResult.BlockedOwnerDeleting)
            is PhysicalAgentSnapshot.Active -> Unit
        }
        if (snapshot == null) {
            return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.StateChangedDuringReconcile(
                    "Cancelling Watchdog snapshot inspection returned null while physical agent ${agentId.value} remained active.",
                ),
            )
        }
        verifyRunGeneration(attempt, expectedRunId)?.let {
            return CancellingWatchdogHandoff.Finished(it.toCancellingResult())
        }
        val handedOff = try {
            turnStore.wakeWatchdogWorkIfClaimed(claimed, recovery = null, wakeEvenIfIdle = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (corrupted: TurnCompanionCorruptedException) {
            gate.reportCompanionCorruption(corrupted.reason, agentId)
            return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.CompanionCorrupted(corrupted.reason),
            )
        }
        if (!handedOff) {
            return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.WatchdogHandoffRejected(
                    "wakeWatchdogWorkIfClaimed rejected cancelling handoff release for agent ${agentId.value}.",
                ),
            )
        }

        val freshAfter = inspectFreshRedis(agentId, attempt, expectedRunId)
        val afterSnapshot = when (freshAfter) {
            is FreshRedisProbe.Ok -> freshAfter.snapshot
            is FreshRedisProbe.Corrupted ->
                return CancellingWatchdogHandoff.Finished(
                    CloudCancellingHandoffReconcileResult.CompanionCorrupted(freshAfter.reason),
                )
            is FreshRedisProbe.RunIdChanged ->
                return CancellingWatchdogHandoff.Finished(
                    CloudCancellingHandoffReconcileResult.RunIdChanged(expectedRunId, freshAfter.observedRunId),
                )
            is FreshRedisProbe.Superseded ->
                return CancellingWatchdogHandoff.Finished(
                    CloudCancellingHandoffReconcileResult.Superseded(freshAfter.currentAttempt),
                )
        }
        if (afterSnapshot.isCleanlyAbsentForRecovery()) {
            return CancellingWatchdogHandoff.Finished(
                CloudCancellingHandoffReconcileResult.AlreadyClearedInRedis(afterSnapshot.observedAtMs),
            )
        }
        return when (
            val reconfirmed = validateAndConfirmCancellingSnapshot(
                agentId = agentId,
                pgStatus = pgStatus,
                snapshot = afterSnapshot,
                attempt = attempt,
                expectedRunId = expectedRunId,
            )
        ) {
            is ConfirmedCancellingState.Done -> CancellingWatchdogHandoff.Finished(reconfirmed.result)
            is ConfirmedCancellingState.Ready -> when {
                reconfirmed.isLiveLease -> CancellingWatchdogHandoff.Finished(
                    CloudCancellingHandoffReconcileResult.LiveCancellingActive(
                        leaseId = reconfirmed.cancellingTurn.leaseId,
                        companion = reconfirmed.issuedCompanion,
                        confirmedProvisional = reconfirmed.confirmedProvisional,
                    ),
                )
                reconfirmed.hasActiveClaim -> CancellingWatchdogHandoff.Finished(
                    CloudCancellingHandoffReconcileResult.WatchdogClaimPending(
                        "Active Watchdog claim reappeared for agent ${agentId.value} after handoff.",
                    ),
                )
                else -> CancellingWatchdogHandoff.HandedOff(reconfirmed.cancellingTurn)
            }
        }
    }

    private suspend fun runPriorityCancellingSettler(
        settler: CloudPriorityCancellingHandoffSettler,
        agentId: AgentId,
        owner: UserContext,
        pgStatus: TurnHandoffStatus,
        retained: TurnState.Active,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
        allowWatchdogRetry: Boolean,
    ): CloudCancellingHandoffReconcileResult {
        verifyRunGeneration(attempt, expectedRunId)?.let { return it.toCancellingResult() }
        return when (val outcome = settler.settleRetainedCancellingHandoff(agentId, owner, pgStatus, retained)) {
            is CloudCancellingHandoffSettlementAttempt.Settled -> {
                if (outcome.turnClock != pgStatus.turnClock) {
                    CloudCancellingHandoffReconcileResult.TurnClockMismatch(
                        expected = pgStatus.turnClock,
                        actual = outcome.turnClock,
                    )
                } else {
                    CloudCancellingHandoffReconcileResult.SettledByInheritance(outcome.turnClock)
                }
            }
            is CloudCancellingHandoffSettlementAttempt.LiveTakeoverInProgress ->
                CloudCancellingHandoffReconcileResult.LiveTakeoverInProgress(outcome.activeLeaseId)
            CloudCancellingHandoffSettlementAttempt.AlreadyCleared -> {
                val fresh = inspectFreshRedis(agentId, attempt, expectedRunId)
                when (fresh) {
                    is FreshRedisProbe.Ok ->
                        if (fresh.snapshot.isCleanlyAbsentForRecovery()) {
                            CloudCancellingHandoffReconcileResult.AlreadyClearedInRedis(fresh.snapshot.observedAtMs)
                        } else {
                            CloudCancellingHandoffReconcileResult.StateChangedDuringReconcile(
                                "Settler reported AlreadyCleared for agent ${agentId.value}, but Redis is not cleanly absent.",
                            )
                        }
                    is FreshRedisProbe.Corrupted ->
                        CloudCancellingHandoffReconcileResult.CompanionCorrupted(fresh.reason)
                    is FreshRedisProbe.RunIdChanged ->
                        CloudCancellingHandoffReconcileResult.RunIdChanged(expectedRunId, fresh.observedRunId)
                    is FreshRedisProbe.Superseded ->
                        CloudCancellingHandoffReconcileResult.Superseded(fresh.currentAttempt)
                }
            }
            is CloudCancellingHandoffSettlementAttempt.RecoveryPending -> {
                if (!allowWatchdogRetry) {
                    return CloudCancellingHandoffReconcileResult.WatchdogClaimPending(outcome.detail)
                }
                when (
                    val handoff = handoffExpiredCancellingViaWatchdog(
                        agentId = agentId,
                        owner = owner,
                        pgStatus = pgStatus,
                        retained = retained,
                        attempt = attempt,
                        expectedRunId = expectedRunId,
                    )
                ) {
                    is CancellingWatchdogHandoff.Finished -> handoff.result
                    is CancellingWatchdogHandoff.HandedOff -> runPriorityCancellingSettler(
                        settler = settler,
                        agentId = agentId,
                        owner = owner,
                        pgStatus = pgStatus,
                        retained = handoff.retained,
                        attempt = attempt,
                        expectedRunId = expectedRunId,
                        allowWatchdogRetry = false,
                    )
                }
            }
            is CloudCancellingHandoffSettlementAttempt.Unconfirmed ->
                CloudCancellingHandoffReconcileResult.SettlementUnconfirmed(outcome.detail)
            is CloudCancellingHandoffSettlementAttempt.CompanionCorrupted -> {
                gate.reportCompanionCorruption(outcome.reason, agentId)
                CloudCancellingHandoffReconcileResult.CompanionCorrupted(outcome.reason)
            }
            is CloudCancellingHandoffSettlementAttempt.Unavailable ->
                CloudCancellingHandoffReconcileResult.SettlerUnavailable(outcome.detail)
        }
    }

    private suspend fun inspectFreshRedis(
        agentId: AgentId,
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): FreshRedisProbe {
        currentCoroutineContext().ensureActive()
        val beforeAttempt = currentActiveRecoveryAttemptOrNull(gate)
        if (beforeAttempt != attempt) {
            return FreshRedisProbe.Superseded(beforeAttempt)
        }
        val observedRunId = turnStore.readServerRunId()
        if (observedRunId != expectedRunId) {
            return FreshRedisProbe.RunIdChanged(observedRunId)
        }
        val snapshot = turnStore.inspectLiveTurnObservation(agentId)
        val check = snapshot.companionCheck
        if (check is LiveTurnCompanionCheck.Corrupted) {
            gate.reportCompanionCorruption(check.reason, agentId)
            return FreshRedisProbe.Corrupted(check.reason)
        }
        val afterAttempt = currentActiveRecoveryAttemptOrNull(gate)
        if (afterAttempt != attempt) {
            return FreshRedisProbe.Superseded(afterAttempt)
        }
        return FreshRedisProbe.Ok(snapshot)
    }

    private suspend fun verifyRunGeneration(
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): GenerationFenceFailure? {
        currentCoroutineContext().ensureActive()
        val currentAttempt = currentActiveRecoveryAttemptOrNull(gate)
        if (currentAttempt != attempt) {
            return GenerationFenceFailure.Superseded(currentAttempt)
        }
        val observedRunId = turnStore.readServerRunId()
        if (observedRunId != expectedRunId) {
            return GenerationFenceFailure.RunIdChanged(expectedRunId, observedRunId)
        }
        val afterAttempt = currentActiveRecoveryAttemptOrNull(gate)
        if (afterAttempt != attempt) {
            return GenerationFenceFailure.Superseded(afterAttempt)
        }
        return null
    }

    private fun resolveActiveAttempt(explicitAttempt: CloudRecoveryAttempt?): CloudRecoveryAttempt? {
        val current = currentActiveRecoveryAttemptOrNull(gate) ?: return null
        if (explicitAttempt != null && current != explicitAttempt) return null
        return current
    }

    private suspend fun notifyWatchdogSettledBestEffort(
        agentId: AgentId,
        leaseId: TurnLeaseId?,
    ) {
        val callback = onWatchdogSettled ?: return
        try {
            callback(agentId, leaseId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            serverLogger.warn(failure) {
                "Failed to run post-Watchdog settlement hook for agent=${agentId.value} leaseId=${leaseId?.value}."
            }
        }
    }
}

private sealed interface FreshRedisProbe {
    data class Ok(val snapshot: LiveTurnObservationSnapshot) : FreshRedisProbe
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : FreshRedisProbe
    data class RunIdChanged(val observedRunId: RedisServerRunId) : FreshRedisProbe
    data class Superseded(val currentAttempt: CloudRecoveryAttempt?) : FreshRedisProbe
}

private sealed interface GenerationFenceFailure {
    data class RunIdChanged(
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId,
    ) : GenerationFenceFailure

    data class Superseded(val currentAttempt: CloudRecoveryAttempt?) : GenerationFenceFailure

    fun toCancellingResult(): CloudCancellingHandoffReconcileResult = when (this) {
        is RunIdChanged -> CloudCancellingHandoffReconcileResult.RunIdChanged(expectedRunId, observedRunId)
        is Superseded -> CloudCancellingHandoffReconcileResult.Superseded(currentAttempt)
    }

    fun toStaleResult(): CloudStaleExecutionReconcileResult = when (this) {
        is RunIdChanged -> CloudStaleExecutionReconcileResult.RunIdChanged(expectedRunId, observedRunId)
        is Superseded -> CloudStaleExecutionReconcileResult.Superseded(currentAttempt)
    }
}

private sealed interface ConfirmedCancellingState {
    data class Ready(
        val cancellingTurn: TurnState.Active,
        val issuedCompanion: LiveTurnCompanionState.Issued,
        val confirmedProvisional: Boolean,
        val isLiveLease: Boolean,
        val hasActiveClaim: Boolean,
    ) : ConfirmedCancellingState

    data class Done(val result: CloudCancellingHandoffReconcileResult) : ConfirmedCancellingState
}

private sealed interface CancellingWatchdogHandoff {
    data class HandedOff(val retained: TurnState.Active) : CancellingWatchdogHandoff
    data class Finished(val result: CloudCancellingHandoffReconcileResult) : CancellingWatchdogHandoff
}

private fun currentActiveRecoveryAttemptOrNull(gate: CloudTurnRecoveryGate): CloudRecoveryAttempt? =
    (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt

private fun TurnHandoffStatus.toCommittedPgTurn(): CommittedPgTurn = CommittedPgTurn(
    turnClock = turnClock,
    turnOpen = turnOpen,
    cancellingHandoffPending = cancellingHandoffPending,
)

private fun isProtectedCancellingForPg(
    turn: TurnState.Active,
    pgTurnClock: TurnClock,
): Boolean {
    if (turn.phase !is TurnPhase.Cancelling) return false
    val turnClock = turn.turnClock ?: return true
    return turnClock.value >= pgTurnClock.value
}
