package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffAgentRow
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffScanMaxLimit
import io.github.stream29.kodex.agentstorage.postgres.CancellingHandoffScanPage
import io.github.stream29.kodex.agentstorage.postgres.UnclosedTurnAgentRow
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnResolution
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.resolveWith
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxBatchSize
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.agentturn.redis.LiveRetainedCandidatesResult
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Authoritative PostgreSQL turn/handoff lookup result for one candidate in the §3.5 reconciliation
 * union. Distinguishes an accessible active agent row ([Present]) from a confirmed physically
 * deleted row ([AbsentOrDeleted]) without fabricating `TurnClock(0)` or bypassing tenant isolation.
 *
 * `OwnerDeleting`, unauthorized, `activeAgentOwner == null`, and unobserved candidates are NOT
 * physical deletions and must never be mapped to [AbsentOrDeleted]; omitting them from the returned
 * map causes the scanner to keep recovery blocked without clearing Redis retained state or
 * fabricating `Idle`.
 */
internal sealed interface CloudRecoveryPgTurnLookup {
    data class Present(
        val status: TurnHandoffStatus,
        val tenantId: TenantId? = null,
    ) : CloudRecoveryPgTurnLookup {
        val committedTurn: CommittedPgTurn
            get() = CommittedPgTurn(
                turnClock = status.turnClock,
                turnOpen = status.turnOpen,
                cancellingHandoffPending = status.cancellingHandoffPending,
            )
    }

    /**
     * Confirmed physically absent (`agents` row physically deleted in PG, §3.5 step 4).
     * Must never be used for `OwnerDeleting`, unauthorized, `owner == null`, or unobserved rows.
     */
    data object AbsentOrDeleted : CloudRecoveryPgTurnLookup
}

/**
 * Required external PostgreSQL and recovery action ports consumed by [CloudTurnRecoveryScanner]
 * (§3.5 steps 3–6).
 *
 * Carries zero default no-op implementations: concrete PG reads, conditional cleanup, missing-retained
 * receipt recovery, and priority cancelling-handoff settlement are wired by sibling units and root
 * assembly. After every action callback returns, [CloudTurnRecoveryScanner] always re-reads fresh
 * authoritative PG and Redis evidence before accepting any candidate into
 * [CloudLiveReplacementBaseline].
 */
internal interface CloudTurnRecoveryScanOperations {
    /**
     * Bounded ascending-`agentId` keyset scan over `WHERE turn_status <> 'parked'`
     * (`PostgresDatabase.scanUnclosedTurnAgents`). A page smaller than [limit] signals EOF.
     */
    suspend fun scanUnclosedTurnAgentsPage(
        limit: Int,
        afterAgentId: AgentId?,
    ): List<UnclosedTurnAgentRow>

    /**
     * Bounded ascending-`agentId` keyset scan over `WHERE cancelling_handoff_pending`
     * (`PostgresDatabase.scanCancellingHandoffAgents`, hitting `idx_agents_cancelling_handoff`).
     */
    suspend fun scanCancellingHandoffAgentsPage(
        limit: Int,
        afterAgentId: AgentId?,
    ): CancellingHandoffScanPage

    /**
     * Reads authoritative PG turn/handoff status for a bounded batch (`<= 128`) of candidates from
     * the PG + Redis union, preserving tenant and authorization boundaries. Any omitted candidate
     * is treated as uncertain and blocks gate reopening rather than being guessed absent or `Idle`.
     */
    suspend fun readPgTurnStatuses(
        agentIds: Set<AgentId>,
    ): Map<AgentId, CloudRecoveryPgTurnLookup>

    /**
     * §3.5 step 5 required port for an agent whose PG `cancelling_handoff_pending == true` while
     * Redis live/retained/claim/companion state was independently verified empty, directly matching
     * [recoverMissingRetainedCancellingHandoffRow]. Callers bind `(database, turnStore)` around
     * [recoverMissingRetainedCancellingHandoffRow] without fabricating `TenantId` or PG evidence.
     * The scanner always re-reads real PG and Redis evidence after this call rather than trusting
     * the result alone.
     */
    suspend fun recoverMissingRetainedCancellingHandoff(
        row: CancellingHandoffAgentRow,
        attempt: CloudRecoveryAttempt,
        gate: CloudTurnRecoveryGate,
    ): CloudMissingRetainedRecoveryResult

    /**
     * §3.5 step 4 required port for a valid existing cancelling handoff observed in PG/Redis
     * (`p:<k>` or `i:<k>:s` in `Cancelling` phase). Concrete priority recovery or settlement lives
     * in sibling units/root; the scanner always re-reads real PG and Redis evidence afterward.
     */
    suspend fun reconcileExistingCancellingHandoff(
        agentId: AgentId,
        pgStatus: TurnHandoffStatus,
        tenantId: TenantId?,
        observation: LiveTurnObservationSnapshot,
    )

    /**
     * §3.5 step 4 required port for deleted agents still present in Redis, orphaned unclosed PG
     * non-cancelling turns (`turnOpen == true` with empty Redis), or expired/older-clock stale
     * non-cancelling Redis retained/claim state. Must clean conditionally by clock/lease only
     * (never deleting valid cancelling handoff evidence); the scanner always re-reads real PG and
     * Redis evidence afterward.
     */
    suspend fun reconcileDeletedOrStaleExecution(
        agentId: AgentId,
        pgLookup: CloudRecoveryPgTurnLookup,
        observation: LiveTurnObservationSnapshot,
    )
}

/** Structured diagnostic explaining why a §3.5 recovery scan round remained blocked. */
internal sealed interface CloudRecoveryScanIssue {
    data class PgUnclosedScanFailed(val cause: Throwable) : CloudRecoveryScanIssue
    data class PgCancellingHandoffScanFailed(val cause: Throwable) : CloudRecoveryScanIssue
    data class RedisRetainedDiscoveryFailed(val cause: Throwable) : CloudRecoveryScanIssue
    data class DiscoveryCircuitBreakerTripped(val candidateCount: Long, val limit: Int) : CloudRecoveryScanIssue
    data class RetainedIndexCorrupted(val reason: LiveTurnCompanionCorruption) : CloudRecoveryScanIssue
    data class BatchObservationFailed(val agentIds: Set<AgentId>, val cause: Throwable) : CloudRecoveryScanIssue
    data class PgStatusLookupFailed(val agentIds: Set<AgentId>, val cause: Throwable) : CloudRecoveryScanIssue
    data class PgStatusOmitted(val agentId: AgentId) : CloudRecoveryScanIssue
    data class RedisObservationOmitted(val agentId: AgentId) : CloudRecoveryScanIssue
    data class CompanionCorrupted(val agentId: AgentId, val reason: LiveTurnCompanionCorruption) : CloudRecoveryScanIssue
    data class ProvisionalPendingAheadOfPg(val agentId: AgentId, val turnClock: TurnClock) : CloudRecoveryScanIssue
    data class PgBehindRedis(val agentId: AgentId) : CloudRecoveryScanIssue
    data class MissingRetainedRecoveryBlocked(
        val agentId: AgentId,
        val result: CloudMissingRetainedRecoveryResult,
    ) : CloudRecoveryScanIssue
    data class UnresolvedRecoveryRequired(val agentId: AgentId, val turnClock: TurnClock) : CloudRecoveryScanIssue
    data class UnresolvedAfterReconciliation(val agentId: AgentId, val detail: String) : CloudRecoveryScanIssue
    data class ActionFailed(val agentId: AgentId, val action: String, val cause: Throwable) : CloudRecoveryScanIssue
}

/** Result of executing one §3.5 recovery scan and evidence/baseline assembly pass for an attempt. */
internal sealed interface CloudTurnRecoveryScanOutcome {
    /**
     * All PG two-way scans, Redis `HLEN->HKEYS` discovery, bounded `<= 128` batch reads, run-id
     * consistency checks, and mandatory post-action re-reads succeeded with zero blocking agents;
     * [evidence] and [baseline] are ready for [CloudTurnRecoveryGate.completeRecovery].
     */
    data class ReadyToComplete(
        val evidence: CloudTurnRecoveryEvidence,
        val baseline: CloudLiveReplacementBaseline,
    ) : CloudTurnRecoveryScanOutcome {
        init {
            require(evidence.isCompleteAndClear) {
                "ReadyToComplete requires complete and clear recovery evidence."
            }
        }
    }

    /**
     * Scan incomplete, circuit-breaker tripped, companion corrupted, or one or more candidates
     * remained unresolved/uncertain; gate must stay closed and no replacement baseline is fabricated.
     * [evidence] is non-null only when an authoritative Redis `observedAtMs` was actually sampled.
     */
    data class Blocked(
        val attempt: CloudRecoveryAttempt,
        val evidence: CloudTurnRecoveryEvidence?,
        val issues: List<CloudRecoveryScanIssue>,
        val unresolvedBlockingAgentIds: Set<AgentId>,
    ) : CloudTurnRecoveryScanOutcome

    /** Gate attempt was superseded or Redis `run_id` changed during the scan; discard old work. */
    data class Superseded(
        val staleAttempt: CloudRecoveryAttempt,
        val currentAttempt: CloudRecoveryAttempt?,
        val observedRunId: RedisServerRunId? = null,
    ) : CloudTurnRecoveryScanOutcome

    /** Attempt has no bound `targetRunId`; caller must call [CloudTurnRecoveryGate.probeRunGeneration] first. */
    data class AttemptUnbound(val attempt: CloudRecoveryAttempt) : CloudTurnRecoveryScanOutcome

    /** Checking Redis `run_id` failed; admission remains closed without fabricating continuity. */
    data class RunIdVerificationFailed(
        val attempt: CloudRecoveryAttempt,
        val cause: Throwable,
    ) : CloudTurnRecoveryScanOutcome
}

/** Result of running one full scan-and-complete cycle against [CloudTurnRecoveryGate]. */
internal sealed interface CloudTurnRecoveryCycleResult {
    data class Completed(val completion: CloudRecoveryCompletionResult) : CloudTurnRecoveryCycleResult
    data class NotCompleted(val scan: CloudTurnRecoveryScanOutcome) : CloudTurnRecoveryCycleResult
}

/**
 * Orchestrates one §3.5 recovery scan pass for a blocked [CloudRecoveryAttempt], combining:
 * - Full keyset PG scans (`WHERE turn_status <> 'parked'` + `WHERE cancelling_handoff_pending`),
 * - Atomic Redis `HLEN <= 1024 -> HKEYS watchdog:turn_states` discovery (never truncating),
 * - Union batch inspection in chunks of at most [LiveDiscoveryMaxBatchSize] (`128`),
 * - Run-generation consistency checks via [RedisTurnStoreHandle.readServerRunId] at entry, before
 *   reconciliation actions, and before assembling [CloudLiveReplacementBaseline],
 * - Required external suspend action ports for missing-retained receipt recovery, valid existing
 *   cancelling handoff reconciliation, and stale/deleted execution cleanup with mandatory
 *   post-action re-read of real PG and Redis evidence.
 *
 * Never fabricates `Idle` from `!turnOpen` or an empty Redis set alone, never mints complete
 * evidence when any scan/candidate is uncertain or corrupted, and never creates new Redis clients.
 */
internal class CloudTurnRecoveryScanner(
    private val gate: CloudTurnRecoveryGate,
    private val turnStore: RedisTurnStoreHandle,
    private val operations: CloudTurnRecoveryScanOperations,
    private val pgUnclosedPageSize: Int = 100,
    private val pgHandoffPageSize: Int = 100,
    private val maxRetainedCandidates: Int = LiveDiscoveryMaxRetainedCandidates,
) {
    init {
        require(pgUnclosedPageSize in 1..CancellingHandoffScanMaxLimit) {
            "pgUnclosedPageSize must be in 1..$CancellingHandoffScanMaxLimit, got $pgUnclosedPageSize."
        }
        require(pgHandoffPageSize in 1..CancellingHandoffScanMaxLimit) {
            "pgHandoffPageSize must be in 1..$CancellingHandoffScanMaxLimit, got $pgHandoffPageSize."
        }
        require(maxRetainedCandidates in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxRetainedCandidates must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxRetainedCandidates."
        }
    }

    /**
     * Executes one full scan pass for [attempt] and, only when [CloudTurnRecoveryScanOutcome.ReadyToComplete]
     * is produced, submits the verified evidence and replacement baseline to
     * [CloudTurnRecoveryGate.completeRecovery].
     */
    suspend fun scanAndComplete(attempt: CloudRecoveryAttempt): CloudTurnRecoveryCycleResult {
        val scan = scanAttempt(attempt)
        return when (scan) {
            is CloudTurnRecoveryScanOutcome.ReadyToComplete ->
                CloudTurnRecoveryCycleResult.Completed(gate.completeRecovery(scan.evidence, scan.baseline))
            is CloudTurnRecoveryScanOutcome.Superseded -> {
                val updatedScan = if (scan.observedRunId != null && scan.observedRunId != attempt.targetRunId) {
                    val probe = gate.probeRunGeneration()
                    val freshAttempt = (probe as? CloudRunGenerationProbeResult.RecoveryRequired)?.attempt
                        ?: (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt
                    scan.copy(currentAttempt = freshAttempt)
                } else {
                    scan
                }
                CloudTurnRecoveryCycleResult.NotCompleted(updatedScan)
            }
            is CloudTurnRecoveryScanOutcome.Blocked,
            is CloudTurnRecoveryScanOutcome.AttemptUnbound,
            is CloudTurnRecoveryScanOutcome.RunIdVerificationFailed,
            -> CloudTurnRecoveryCycleResult.NotCompleted(scan)
        }
    }

    /**
     * Runs the bounded §3.5 scan and evidence/baseline assembly for [attempt] without self-reopening
     * [gate]. Preserves coroutine cancellation and fails closed on any incomplete, corrupted, or
     * unconfirmed evidence.
     */
    suspend fun scanAttempt(attempt: CloudRecoveryAttempt): CloudTurnRecoveryScanOutcome {
        currentCoroutineContext().ensureActive()
        val targetRunId = attempt.targetRunId
            ?: return CloudTurnRecoveryScanOutcome.AttemptUnbound(attempt)
        checkAttemptCurrent(attempt)?.let { return it }
        verifyRunIdConsistent(attempt, targetRunId)?.let { return it }

        val issues = mutableListOf<CloudRecoveryScanIssue>()
        val unresolvedBlocking = LinkedHashSet<AgentId>()

        // 1. Complete PG path A: WHERE turn_status <> 'parked' (keyset ascending agent_id).
        val unclosedById = LinkedHashMap<AgentId, UnclosedTurnAgentRow>()
        val pgUnclosedScanComplete = scanAllUnclosedTurns(attempt, unclosedById, issues)
            ?: return supersededOutcome(attempt)

        // 2. Complete PG path B: WHERE cancelling_handoff_pending (partial index keyset scan).
        val handoffById = LinkedHashMap<AgentId, CancellingHandoffAgentRow>()
        val pgCancellingHandoffScanComplete = scanAllCancellingHandoffs(attempt, handoffById, issues)
            ?: return supersededOutcome(attempt)

        // 3. Atomic Redis retained full-set discovery: HLEN <= 1024 -> HKEYS watchdog:turn_states.
        checkAttemptCurrent(attempt)?.let { return it }
        val redisRetainedIds = LinkedHashSet<AgentId>()
        var latestObservedAtMs: Long? = null
        val redisRetainedDiscoveryComplete: Boolean = try {
            when (val discovery = turnStore.listRetainedTurnCandidates(maxRetainedCandidates)) {
                is LiveRetainedCandidatesResult.Complete -> {
                    redisRetainedIds.addAll(discovery.agentIds)
                    latestObservedAtMs = discovery.observedAtMs
                    true
                }
                is LiveRetainedCandidatesResult.CircuitBreakerTripped -> {
                    latestObservedAtMs = discovery.observedAtMs
                    issues += CloudRecoveryScanIssue.DiscoveryCircuitBreakerTripped(
                        candidateCount = discovery.candidateCount,
                        limit = discovery.limit,
                    )
                    false
                }
                is LiveRetainedCandidatesResult.Corrupted -> {
                    latestObservedAtMs = discovery.observedAtMs
                    issues += CloudRecoveryScanIssue.RetainedIndexCorrupted(discovery.reason)
                    false
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            issues += CloudRecoveryScanIssue.RedisRetainedDiscoveryFailed(failure)
            false
        }

        val unionIds = buildList {
            val seen = LinkedHashSet<AgentId>(unclosedById.size + handoffById.size + redisRetainedIds.size)
            seen.addAll(unclosedById.keys)
            seen.addAll(handoffById.keys)
            seen.addAll(redisRetainedIds)
            addAll(seen)
            sortBy { it.value }
        }

        if (!pgUnclosedScanComplete || !pgCancellingHandoffScanComplete || !redisRetainedDiscoveryComplete) {
            unresolvedBlocking.addAll(handoffById.keys)
            val blockedEvidence = latestObservedAtMs?.let { observedAt ->
                CloudTurnRecoveryEvidence(
                    attempt = attempt,
                    verifiedRunId = targetRunId,
                    observedAtMs = observedAt,
                    pgUnclosedScanComplete = pgUnclosedScanComplete,
                    pgCancellingHandoffScanComplete = pgCancellingHandoffScanComplete,
                    redisRetainedDiscoveryComplete = redisRetainedDiscoveryComplete,
                    checkedCandidateCount = unionIds.size,
                    unresolvedBlockingAgentIds = unresolvedBlocking.toSet(),
                )
            }
            return CloudTurnRecoveryScanOutcome.Blocked(
                attempt = attempt,
                evidence = blockedEvidence,
                issues = issues.toList(),
                unresolvedBlockingAgentIds = unresolvedBlocking.toSet(),
            )
        }

        val baseObservedAtMs = checkNotNull(latestObservedAtMs) {
            "Completed Redis retained discovery must provide observedAtMs."
        }
        if (unionIds.isEmpty()) {
            checkAttemptCurrent(attempt)?.let { return it }
            verifyRunIdConsistent(attempt, targetRunId)?.let { return it }
            val evidence = CloudTurnRecoveryEvidence(
                attempt = attempt,
                verifiedRunId = targetRunId,
                observedAtMs = baseObservedAtMs,
                pgUnclosedScanComplete = true,
                pgCancellingHandoffScanComplete = true,
                redisRetainedDiscoveryComplete = true,
                checkedCandidateCount = 0,
                unresolvedBlockingAgentIds = emptySet(),
            )
            val baseline = CloudLiveReplacementBaseline(
                attempt = attempt,
                runId = targetRunId,
                observedAtMs = baseObservedAtMs,
                entries = emptyMap(),
                mode = LiveBaselineMode.Replace,
            )
            return CloudTurnRecoveryScanOutcome.ReadyToComplete(evidence = evidence, baseline = baseline)
        }

        // 4. Bounded <= 128 batch Redis observations & authoritative PG status reads for the union.
        val observationsById = LinkedHashMap<AgentId, LiveTurnObservationSnapshot>(unionIds.size)
        val pgLookupsById = LinkedHashMap<AgentId, CloudRecoveryPgTurnLookup>(unionIds.size)
        var maxObservedAtMs = baseObservedAtMs

        for (batch in unionIds.chunked(LiveDiscoveryMaxBatchSize)) {
            currentCoroutineContext().ensureActive()
            checkAttemptCurrent(attempt)?.let { return it }
            val batchSet = LinkedHashSet(batch)
            val batchObs = try {
                turnStore.inspectLiveTurnObservations(batch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issues += CloudRecoveryScanIssue.BatchObservationFailed(batchSet, failure)
                unresolvedBlocking.addAll(batchSet)
                continue
            }
            for (agentId in batch) {
                val snap = batchObs[agentId]
                if (snap == null) {
                    issues += CloudRecoveryScanIssue.RedisObservationOmitted(agentId)
                    unresolvedBlocking.add(agentId)
                } else {
                    observationsById[agentId] = snap
                    if (snap.observedAtMs > maxObservedAtMs) {
                        maxObservedAtMs = snap.observedAtMs
                    }
                }
            }

            val batchPg = try {
                operations.readPgTurnStatuses(batchSet)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                issues += CloudRecoveryScanIssue.PgStatusLookupFailed(batchSet, failure)
                unresolvedBlocking.addAll(batchSet)
                continue
            }
            for (agentId in batch) {
                val lookup = batchPg[agentId]
                if (lookup == null) {
                    issues += CloudRecoveryScanIssue.PgStatusOmitted(agentId)
                    unresolvedBlocking.add(agentId)
                } else {
                    pgLookupsById[agentId] = lookup
                }
            }
        }

        // Verify run_id consistency before executing any per-agent recovery/cleanup ports.
        checkAttemptCurrent(attempt)?.let { return it }
        verifyRunIdConsistent(attempt, targetRunId)?.let { return it }

        // 5. Reconcile each candidate; every action port triggers mandatory PG + Redis re-read.
        val baselineEntries = LinkedHashMap<AgentId, VerifiedLiveBaselineEntry>()
        for (agentId in unionIds) {
            currentCoroutineContext().ensureActive()
            checkAttemptCurrent(attempt)?.let { return it }
            if (agentId in unresolvedBlocking) continue
            val snapshot = observationsById[agentId]
            val pgLookup = pgLookupsById[agentId]
            if (snapshot == null || pgLookup == null) {
                unresolvedBlocking.add(agentId)
                continue
            }
            when (
                val step = reconcileCandidate(
                    attempt = attempt,
                    agentId = agentId,
                    initialLookup = pgLookup,
                    initialSnapshot = snapshot,
                    handoffHint = handoffById[agentId],
                    baselineEntries = baselineEntries,
                    unresolvedBlocking = unresolvedBlocking,
                    issues = issues,
                )
            ) {
                is ReconcileCandidateStep.Abort -> return step.outcome
                is ReconcileCandidateStep.Continue -> {
                    val reconciledObservedAt = step.observedAtMs
                    if (reconciledObservedAt != null && reconciledObservedAt > maxObservedAtMs) {
                        maxObservedAtMs = reconciledObservedAt
                    }
                }
            }
        }

        // 6. Final attempt & run_id consistency check before returning evidence + baseline.
        checkAttemptCurrent(attempt)?.let { return it }
        verifyRunIdConsistent(attempt, targetRunId)?.let { return it }

        val evidence = CloudTurnRecoveryEvidence(
            attempt = attempt,
            verifiedRunId = targetRunId,
            observedAtMs = maxObservedAtMs,
            pgUnclosedScanComplete = true,
            pgCancellingHandoffScanComplete = true,
            redisRetainedDiscoveryComplete = true,
            checkedCandidateCount = unionIds.size,
            unresolvedBlockingAgentIds = unresolvedBlocking.toSet(),
        )
        if (!evidence.isCompleteAndClear || issues.isNotEmpty()) {
            return CloudTurnRecoveryScanOutcome.Blocked(
                attempt = attempt,
                evidence = evidence,
                issues = issues.toList(),
                unresolvedBlockingAgentIds = unresolvedBlocking.toSet(),
            )
        }
        val baseline = CloudLiveReplacementBaseline(
            attempt = attempt,
            runId = targetRunId,
            observedAtMs = maxObservedAtMs,
            entries = baselineEntries,
            mode = LiveBaselineMode.Replace,
        )
        return CloudTurnRecoveryScanOutcome.ReadyToComplete(evidence = evidence, baseline = baseline)
    }

    /**
     * Returns `true` if PG unclosed scan completed cleanly, `false` if it failed with an issue,
     * or `null` if the gate attempt was superseded mid-scan.
     */
    private suspend fun scanAllUnclosedTurns(
        attempt: CloudRecoveryAttempt,
        out: MutableMap<AgentId, UnclosedTurnAgentRow>,
        issues: MutableList<CloudRecoveryScanIssue>,
    ): Boolean? {
        var cursor: AgentId? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            if (checkAttemptCurrent(attempt) != null) return null
            val page = try {
                operations.scanUnclosedTurnAgentsPage(pgUnclosedPageSize, cursor)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                issues += CloudRecoveryScanIssue.PgUnclosedScanFailed(failure)
                return false
            }
            var prevId = cursor
            for (row in page) {
                if (prevId != null && row.agentId.value <= prevId.value) {
                    issues += CloudRecoveryScanIssue.PgUnclosedScanFailed(
                        IllegalStateException(
                            "Non-monotonic agentId order in scanUnclosedTurnAgentsPage: ${row.agentId.value} <= ${prevId.value}.",
                        ),
                    )
                    return false
                }
                out[row.agentId] = row
                prevId = row.agentId
            }
            if (page.size < pgUnclosedPageSize) return true
            cursor = page.last().agentId
        }
    }

    /**
     * Returns `true` if PG cancelling-handoff scan completed cleanly, `false` if it failed with an
     * issue, or `null` if the gate attempt was superseded mid-scan.
     */
    private suspend fun scanAllCancellingHandoffs(
        attempt: CloudRecoveryAttempt,
        out: MutableMap<AgentId, CancellingHandoffAgentRow>,
        issues: MutableList<CloudRecoveryScanIssue>,
    ): Boolean? {
        var cursor: AgentId? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            if (checkAttemptCurrent(attempt) != null) return null
            val page = try {
                operations.scanCancellingHandoffAgentsPage(pgHandoffPageSize, cursor)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                issues += CloudRecoveryScanIssue.PgCancellingHandoffScanFailed(failure)
                return false
            }
            var prevId = cursor
            for (row in page.rows) {
                if (prevId != null && row.agentId.value <= prevId.value) {
                    issues += CloudRecoveryScanIssue.PgCancellingHandoffScanFailed(
                        IllegalStateException(
                            "Non-monotonic agentId order in scanCancellingHandoffAgentsPage: ${row.agentId.value} <= ${prevId.value}.",
                        ),
                    )
                    return false
                }
                out[row.agentId] = row
                prevId = row.agentId
            }
            if (!page.hasMore) return true
            cursor = page.nextAfterAgentId ?: run {
                issues += CloudRecoveryScanIssue.PgCancellingHandoffScanFailed(
                    IllegalStateException("scanCancellingHandoffAgentsPage reported hasMore=true with empty rows."),
                )
                return false
            }
        }
    }

    private suspend fun reconcileCandidate(
        attempt: CloudRecoveryAttempt,
        agentId: AgentId,
        initialLookup: CloudRecoveryPgTurnLookup,
        initialSnapshot: LiveTurnObservationSnapshot,
        handoffHint: CancellingHandoffAgentRow?,
        baselineEntries: MutableMap<AgentId, VerifiedLiveBaselineEntry>,
        unresolvedBlocking: MutableSet<AgentId>,
        issues: MutableList<CloudRecoveryScanIssue>,
    ): ReconcileCandidateStep {
        val initialCheck = initialSnapshot.companionCheck
        if (initialCheck is LiveTurnCompanionCheck.Corrupted) {
            issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, initialCheck.reason)
            unresolvedBlocking.add(agentId)
            return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
        }

        if (initialLookup is CloudRecoveryPgTurnLookup.AbsentOrDeleted) {
            if (initialSnapshot.isCleanlyAbsentForRecovery()) {
                return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
            }
            return ReconcileCandidateStep.Continue(
                runActionAndReVerify(
                    agentId = agentId,
                    actionName = "reconcile_deleted_execution",
                    baselineEntries = baselineEntries,
                    unresolvedBlocking = unresolvedBlocking,
                    issues = issues,
                ) {
                    operations.reconcileDeletedOrStaleExecution(agentId, initialLookup, initialSnapshot)
                },
            )
        }

        val present = initialLookup as CloudRecoveryPgTurnLookup.Present
        val pgStatus = present.status
        val pg = present.committedTurn
        val tenantId = present.tenantId ?: handoffHint?.tenantId
        val resolution = initialSnapshot.resolveWith(pg)

        return when (resolution) {
            is LiveTurnResolution.Corrupted -> {
                issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, resolution.reason)
                unresolvedBlocking.add(agentId)
                ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
            }
            is LiveTurnResolution.RecoveryRequired -> {
                if (!initialSnapshot.isCleanlyAbsentForRecovery()) {
                    issues += CloudRecoveryScanIssue.UnresolvedRecoveryRequired(agentId, resolution.turnClock)
                    unresolvedBlocking.add(agentId)
                    return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                }
                if (handoffHint == null || !pgStatus.cancellingHandoffPending || pgStatus.turnClock.value <= 0L) {
                    issues += CloudRecoveryScanIssue.UnresolvedRecoveryRequired(agentId, resolution.turnClock)
                    unresolvedBlocking.add(agentId)
                    return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                }
                if (present.tenantId != null && present.tenantId != handoffHint.tenantId) {
                    issues += CloudRecoveryScanIssue.UnresolvedAfterReconciliation(
                        agentId = agentId,
                        detail = "PG cancelling-handoff tenant mismatch between scan and status lookup.",
                    )
                    unresolvedBlocking.add(agentId)
                    return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                }
                val row = if (pgStatus == handoffHint.status) handoffHint else handoffHint.copy(status = pgStatus)
                val recoveryResult = try {
                    operations.recoverMissingRetainedCancellingHandoff(
                        row = row,
                        attempt = attempt,
                        gate = gate,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: Exception) {
                    issues += CloudRecoveryScanIssue.ActionFailed(agentId, "recover_missing_retained", failure)
                    unresolvedBlocking.add(agentId)
                    return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                }
                when (recoveryResult) {
                    is CloudMissingRetainedRecoveryResult.ClearedByReceipt -> {
                        val freshObservedAt = reReadAndVerifySettledCandidate(
                            agentId = agentId,
                            baselineEntries = baselineEntries,
                            unresolvedBlocking = unresolvedBlocking,
                            issues = issues,
                        )
                        ReconcileCandidateStep.Continue(
                            maxOf(recoveryResult.observedAtMs, freshObservedAt ?: recoveryResult.observedAtMs),
                        )
                    }
                    is CloudMissingRetainedRecoveryResult.AlreadyCleared -> {
                        val freshObservedAt = reReadAndVerifySettledCandidate(
                            agentId = agentId,
                            baselineEntries = baselineEntries,
                            unresolvedBlocking = unresolvedBlocking,
                            issues = issues,
                        )
                        ReconcileCandidateStep.Continue(
                            maxOf(recoveryResult.observedAtMs, freshObservedAt ?: recoveryResult.observedAtMs),
                        )
                    }
                    is CloudMissingRetainedRecoveryResult.RunIdChanged -> {
                        ReconcileCandidateStep.Abort(
                            CloudTurnRecoveryScanOutcome.Superseded(
                                staleAttempt = attempt,
                                currentAttempt = (gate.state.value as? CloudTurnRecoveryGateState.Recovering)?.attempt,
                                observedRunId = recoveryResult.observedRunId,
                            ),
                        )
                    }
                    is CloudMissingRetainedRecoveryResult.Superseded -> {
                        ReconcileCandidateStep.Abort(
                            CloudTurnRecoveryScanOutcome.Superseded(
                                staleAttempt = attempt,
                                currentAttempt = recoveryResult.currentAttempt,
                            ),
                        )
                    }
                    is CloudMissingRetainedRecoveryResult.RunIdUnbound -> {
                        ReconcileCandidateStep.Abort(
                            CloudTurnRecoveryScanOutcome.AttemptUnbound(recoveryResult.attempt),
                        )
                    }
                    is CloudMissingRetainedRecoveryResult.CompanionCorrupted -> {
                        checkAttemptCurrent(attempt)?.let { superseded ->
                            return ReconcileCandidateStep.Abort(superseded)
                        }
                        issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, recoveryResult.reason)
                        unresolvedBlocking.add(agentId)
                        ReconcileCandidateStep.Continue(recoveryResult.observation.observedAtMs)
                    }
                    is CloudMissingRetainedRecoveryResult.BlockedNoFailureReceipt -> {
                        issues += CloudRecoveryScanIssue.MissingRetainedRecoveryBlocked(agentId, recoveryResult)
                        unresolvedBlocking.add(agentId)
                        ReconcileCandidateStep.Continue(recoveryResult.observedAtMs)
                    }
                    is CloudMissingRetainedRecoveryResult.RedisNotEmpty -> {
                        issues += CloudRecoveryScanIssue.MissingRetainedRecoveryBlocked(agentId, recoveryResult)
                        unresolvedBlocking.add(agentId)
                        ReconcileCandidateStep.Continue(recoveryResult.observation.observedAtMs)
                    }
                    is CloudMissingRetainedRecoveryResult.ClockMismatch,
                    CloudMissingRetainedRecoveryResult.NotAccessible,
                    -> {
                        issues += CloudRecoveryScanIssue.MissingRetainedRecoveryBlocked(agentId, recoveryResult)
                        unresolvedBlocking.add(agentId)
                        ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                    }
                }
            }
            is LiveTurnResolution.ConfirmIssuedRequired -> {
                if (pg.cancellingHandoffPending || initialSnapshot.hasCancellingEvidence()) {
                    ReconcileCandidateStep.Continue(
                        runActionAndReVerify(
                            agentId = agentId,
                            actionName = "reconcile_cancelling_handoff",
                            baselineEntries = baselineEntries,
                            unresolvedBlocking = unresolvedBlocking,
                            issues = issues,
                        ) {
                            operations.reconcileExistingCancellingHandoff(agentId, pgStatus, tenantId, initialSnapshot)
                        },
                    )
                } else {
                    val confirmed = try {
                        turnStore.confirmLiveTurnIssued(agentId, pg)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        issues += CloudRecoveryScanIssue.ActionFailed(agentId, "confirm_live_turn_issued", failure)
                        unresolvedBlocking.add(agentId)
                        return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                    }
                    if (confirmed is LiveTurnConfirmResult.Corrupted) {
                        issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, confirmed.reason)
                        unresolvedBlocking.add(agentId)
                        return ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                    }
                    ReconcileCandidateStep.Continue(
                        reReadAndVerifySettledCandidate(
                            agentId = agentId,
                            baselineEntries = baselineEntries,
                            unresolvedBlocking = unresolvedBlocking,
                            issues = issues,
                        ),
                    )
                }
            }
            is LiveTurnResolution.Resolved -> {
                val state = resolution.state
                when (state) {
                    is LiveTurnState.Active -> {
                        if (pg.cancellingHandoffPending || state.phase is LiveTurnPhase.Cancelling) {
                            ReconcileCandidateStep.Continue(
                                runActionAndReVerify(
                                    agentId = agentId,
                                    actionName = "reconcile_cancelling_handoff",
                                    baselineEntries = baselineEntries,
                                    unresolvedBlocking = unresolvedBlocking,
                                    issues = issues,
                                ) {
                                    operations.reconcileExistingCancellingHandoff(agentId, pgStatus, tenantId, initialSnapshot)
                                },
                            )
                        } else {
                            baselineEntries[agentId] = VerifiedLiveBaselineEntry(pg = pg, state = state)
                            ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                        }
                    }
                    is LiveTurnState.Idle -> {
                        if (!pg.turnOpen && !pg.cancellingHandoffPending && initialSnapshot.isCleanlyAbsentForRecovery()) {
                            baselineEntries[agentId] = VerifiedLiveBaselineEntry(pg = pg, state = state)
                            ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
                        } else {
                            ReconcileCandidateStep.Continue(
                                runActionAndReVerify(
                                    agentId = agentId,
                                    actionName = "reconcile_stale_or_orphaned_turn",
                                    baselineEntries = baselineEntries,
                                    unresolvedBlocking = unresolvedBlocking,
                                    issues = issues,
                                ) {
                                    operations.reconcileDeletedOrStaleExecution(agentId, present, initialSnapshot)
                                },
                            )
                        }
                    }
                }
            }
            is LiveTurnResolution.ProvisionalPending -> {
                issues += CloudRecoveryScanIssue.ProvisionalPendingAheadOfPg(agentId, resolution.turnClock)
                unresolvedBlocking.add(agentId)
                ReconcileCandidateStep.Continue(initialSnapshot.observedAtMs)
            }
            LiveTurnResolution.RefreshPgRequired -> {
                ReconcileCandidateStep.Continue(
                    reReadAndVerifySettledCandidate(
                        agentId = agentId,
                        baselineEntries = baselineEntries,
                        unresolvedBlocking = unresolvedBlocking,
                        issues = issues,
                    ),
                )
            }
            LiveTurnResolution.FallbackRequired -> {
                ReconcileCandidateStep.Continue(
                    runActionAndReVerify(
                        agentId = agentId,
                        actionName = "reconcile_stale_fallback",
                        baselineEntries = baselineEntries,
                        unresolvedBlocking = unresolvedBlocking,
                        issues = issues,
                    ) {
                        operations.reconcileDeletedOrStaleExecution(agentId, present, initialSnapshot)
                    },
                )
            }
        }
    }

    private suspend fun runActionAndReVerify(
        agentId: AgentId,
        actionName: String,
        baselineEntries: MutableMap<AgentId, VerifiedLiveBaselineEntry>,
        unresolvedBlocking: MutableSet<AgentId>,
        issues: MutableList<CloudRecoveryScanIssue>,
        action: suspend () -> Unit,
    ): Long? {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            issues += CloudRecoveryScanIssue.ActionFailed(agentId, actionName, failure)
            unresolvedBlocking.add(agentId)
            return null
        }
        return reReadAndVerifySettledCandidate(
            agentId = agentId,
            baselineEntries = baselineEntries,
            unresolvedBlocking = unresolvedBlocking,
            issues = issues,
        )
    }

    /**
     * Mandatory post-action re-read of real PG and Redis evidence: never trusts an action callback's
     * return value alone, and admits a candidate to [baselineEntries] only when fresh PG and Redis
     * facts jointly prove a clean terminal or active state with no pending/corrupted residue.
     */
    private suspend fun reReadAndVerifySettledCandidate(
        agentId: AgentId,
        baselineEntries: MutableMap<AgentId, VerifiedLiveBaselineEntry>,
        unresolvedBlocking: MutableSet<AgentId>,
        issues: MutableList<CloudRecoveryScanIssue>,
    ): Long? {
        val freshObsMap = try {
            turnStore.inspectLiveTurnObservations(listOf(agentId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            issues += CloudRecoveryScanIssue.BatchObservationFailed(setOf(agentId), failure)
            unresolvedBlocking.add(agentId)
            return null
        }
        val freshSnapshot = freshObsMap[agentId] ?: run {
            issues += CloudRecoveryScanIssue.RedisObservationOmitted(agentId)
            unresolvedBlocking.add(agentId)
            return null
        }
        val freshCheck = freshSnapshot.companionCheck
        if (freshCheck is LiveTurnCompanionCheck.Corrupted) {
            issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, freshCheck.reason)
            unresolvedBlocking.add(agentId)
            return freshSnapshot.observedAtMs
        }
        val freshPgMap = try {
            operations.readPgTurnStatuses(setOf(agentId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            issues += CloudRecoveryScanIssue.PgStatusLookupFailed(setOf(agentId), failure)
            unresolvedBlocking.add(agentId)
            return freshSnapshot.observedAtMs
        }
        val freshPgLookup = freshPgMap[agentId] ?: run {
            issues += CloudRecoveryScanIssue.PgStatusOmitted(agentId)
            unresolvedBlocking.add(agentId)
            return freshSnapshot.observedAtMs
        }
        when (freshPgLookup) {
            CloudRecoveryPgTurnLookup.AbsentOrDeleted -> {
                if (!freshSnapshot.isCleanlyAbsentForRecovery()) {
                    issues += CloudRecoveryScanIssue.UnresolvedAfterReconciliation(
                        agentId = agentId,
                        detail = "Deleted agent still has Redis live, retained, claim, or companion state after cleanup.",
                    )
                    unresolvedBlocking.add(agentId)
                }
                return freshSnapshot.observedAtMs
            }
            is CloudRecoveryPgTurnLookup.Present -> {
                val pg = freshPgLookup.committedTurn
                when (val resolved = freshSnapshot.resolveWith(pg)) {
                    is LiveTurnResolution.Resolved -> {
                        val state = resolved.state
                        when (state) {
                            is LiveTurnState.Active -> {
                                baselineEntries[agentId] = VerifiedLiveBaselineEntry(pg = pg, state = state)
                            }
                            is LiveTurnState.Idle -> {
                                if (!pg.turnOpen && !pg.cancellingHandoffPending && freshSnapshot.isCleanlyAbsentForRecovery()) {
                                    baselineEntries[agentId] = VerifiedLiveBaselineEntry(pg = pg, state = state)
                                } else {
                                    issues += CloudRecoveryScanIssue.UnresolvedAfterReconciliation(
                                        agentId = agentId,
                                        detail = "Idle candidate still has turnOpen=${pg.turnOpen}, cancellingHandoffPending=${pg.cancellingHandoffPending}, or residual Redis state after reconciliation.",
                                    )
                                    unresolvedBlocking.add(agentId)
                                }
                            }
                        }
                    }
                    is LiveTurnResolution.Corrupted -> {
                        issues += CloudRecoveryScanIssue.CompanionCorrupted(agentId, resolved.reason)
                        unresolvedBlocking.add(agentId)
                    }
                    is LiveTurnResolution.ProvisionalPending -> {
                        issues += CloudRecoveryScanIssue.ProvisionalPendingAheadOfPg(agentId, resolved.turnClock)
                        unresolvedBlocking.add(agentId)
                    }
                    is LiveTurnResolution.RecoveryRequired -> {
                        issues += CloudRecoveryScanIssue.UnresolvedRecoveryRequired(agentId, resolved.turnClock)
                        unresolvedBlocking.add(agentId)
                    }
                    LiveTurnResolution.RefreshPgRequired -> {
                        issues += CloudRecoveryScanIssue.PgBehindRedis(agentId)
                        unresolvedBlocking.add(agentId)
                    }
                    is LiveTurnResolution.ConfirmIssuedRequired -> {
                        issues += CloudRecoveryScanIssue.UnresolvedAfterReconciliation(
                            agentId = agentId,
                            detail = "Candidate remained provisional p:${resolved.turnClock.value} after reconciliation.",
                        )
                        unresolvedBlocking.add(agentId)
                    }
                    LiveTurnResolution.FallbackRequired -> {
                        issues += CloudRecoveryScanIssue.UnresolvedAfterReconciliation(
                            agentId = agentId,
                            detail = "Candidate still required fallback after reconciliation.",
                        )
                        unresolvedBlocking.add(agentId)
                    }
                }
                return freshSnapshot.observedAtMs
            }
        }
    }

    private fun checkAttemptCurrent(attempt: CloudRecoveryAttempt): CloudTurnRecoveryScanOutcome.Superseded? {
        val current = gate.state.value
        if (current !is CloudTurnRecoveryGateState.Recovering || current.attempt != attempt) {
            return CloudTurnRecoveryScanOutcome.Superseded(
                staleAttempt = attempt,
                currentAttempt = (current as? CloudTurnRecoveryGateState.Recovering)?.attempt,
            )
        }
        return null
    }

    private fun supersededOutcome(attempt: CloudRecoveryAttempt): CloudTurnRecoveryScanOutcome.Superseded {
        val current = gate.state.value as? CloudTurnRecoveryGateState.Recovering
        return CloudTurnRecoveryScanOutcome.Superseded(
            staleAttempt = attempt,
            currentAttempt = current?.attempt,
        )
    }

    private suspend fun verifyRunIdConsistent(
        attempt: CloudRecoveryAttempt,
        expectedRunId: RedisServerRunId,
    ): CloudTurnRecoveryScanOutcome? {
        val observed = try {
            turnStore.readServerRunId()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return CloudTurnRecoveryScanOutcome.RunIdVerificationFailed(
                attempt = attempt,
                cause = failure,
            )
        }
        if (observed != expectedRunId) {
            val current = gate.state.value as? CloudTurnRecoveryGateState.Recovering
            return CloudTurnRecoveryScanOutcome.Superseded(
                staleAttempt = attempt,
                currentAttempt = current?.attempt,
                observedRunId = observed,
            )
        }
        return null
    }
}

private sealed interface ReconcileCandidateStep {
    data class Continue(val observedAtMs: Long?) : ReconcileCandidateStep
    data class Abort(val outcome: CloudTurnRecoveryScanOutcome) : ReconcileCandidateStep
}

private fun LiveTurnObservationSnapshot.hasCancellingEvidence(): Boolean =
    observation.liveTurn?.phase is TurnPhase.Cancelling ||
        observation.retainedState?.phase is TurnPhase.Cancelling
