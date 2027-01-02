package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.ManagerAuthorizedParentScope
import io.github.stream29.kodex.agentsession.postgres.ManagerDirectChildTurnCandidate
import io.github.stream29.kodex.agentsession.postgres.ManagerMaxDirectChildLookupIds
import io.github.stream29.kodex.agentsession.postgres.ManagerScopeCloseReason
import io.github.stream29.kodex.agentsession.postgres.ManagerScopeReadOutcome
import io.github.stream29.kodex.agentsession.postgres.ManagerScopedAgentSnapshot
import io.github.stream29.kodex.agentsession.postgres.ManagerSubagentHistoryPageRequest
import io.github.stream29.kodex.agentsession.postgres.ManagerSubagentHistorySlice
import io.github.stream29.kodex.agentsession.postgres.ManagerSubagentScope
import io.github.stream29.kodex.agentsession.postgres.ManagerSubagentScopeContext
import io.github.stream29.kodex.agentsession.postgres.ManagerSubagentScopeResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnResolution
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentturn.contract.resolveWith
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxBatchSize
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.agentturn.redis.LiveRetainedCandidatesResult
import io.github.stream29.kodex.agentturn.redis.RedisServerRunId
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionMergeResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AlignedAggregateResult
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.applySubagentParentLiveCorrection
import io.github.stream29.kodex.app.sessioncatalog.contract.composeAgentProjection
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Default upper bound on durable `await_pending` direct children in one manager G106 snapshot (§5.6). */
internal const val DefaultManagerSubagentMaxDurableAwaitChildren: Int =
    ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION

/** Default upper bound on PG `turn_status <> 'parked' OR cancelling_handoff_pending` direct children per parent (§5.6). */
internal const val DefaultManagerSubagentMaxParentLiveCandidates: Int =
    ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION

/** Default bounded PG↔Redis convergence passes before failing closed on unsettled concurrent activity. */
internal const val DefaultManagerSubagentMaxReconcilePasses: Int = 2

/** Hard upper bound on PG↔Redis reconcile passes to prevent unbounded retry loops. */
internal const val MaxManagerSubagentReconcilePasses: Int = 4

/** Validated runtime limits for server-side cross-owner manager G106 snapshots (§3.3, §4.5, §5.6). */
internal data class ManagerSubagentReaderConfig(
    val maxRetainedCandidates: Int = LiveDiscoveryMaxRetainedCandidates,
    val liveObservationBatchSize: Int = LiveDiscoveryMaxBatchSize,
    val maxParentLiveCandidates: Int = DefaultManagerSubagentMaxParentLiveCandidates,
    val maxReconcilePasses: Int = DefaultManagerSubagentMaxReconcilePasses,
) {
    init {
        require(maxRetainedCandidates in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxRetainedCandidates must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxRetainedCandidates."
        }
        require(liveObservationBatchSize in 1..LiveDiscoveryMaxBatchSize) {
            "liveObservationBatchSize must be in 1..$LiveDiscoveryMaxBatchSize, got $liveObservationBatchSize."
        }
        require(maxParentLiveCandidates in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxParentLiveCandidates must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxParentLiveCandidates."
        }
        require(maxReconcilePasses in 1..MaxManagerSubagentReconcilePasses) {
            "maxReconcilePasses must be in 1..$MaxManagerSubagentReconcilePasses, got $maxReconcilePasses."
        }
    }
}

/**
 * Validated server-side cross-owner manager G106 read request (§4.5, §5.4, §5.6, §6.3).
 *
 * Never accepts client-supplied active sets, target owner personal watermarks `H`, or `Observe`-only
 * grants. When [includeHistory] is `false`, [historyPage] must stay at the initial zero-cursor
 * boundary.
 */
internal data class ManagerSubagentReadRequest(
    val parentAgentId: AgentId,
    val includeHistory: Boolean = true,
    val historyPage: ManagerSubagentHistoryPageRequest = ManagerSubagentHistoryPageRequest(),
    val maxDurableAwaitChildren: Int = DefaultManagerSubagentMaxDurableAwaitChildren,
) {
    init {
        require(maxDurableAwaitChildren in 1..DefaultManagerSubagentMaxDurableAwaitChildren) {
            "maxDurableAwaitChildren must be in 1..$DefaultManagerSubagentMaxDurableAwaitChildren, " +
                "got $maxDurableAwaitChildren."
        }
        if (!includeHistory) {
            require(
                historyPage.segment.segmentIndex == 0 &&
                    historyPage.segment.segmentStartExclusive == null &&
                    historyPage.afterKeyExclusive == null,
            ) {
                "historyPage segment/cursor must be initial when includeHistory == false."
            }
        }
    }
}

/** Non-throwing request validator for U14/route handlers. */
internal fun validateManagerSubagentReadRequestOrNull(
    parentAgentId: AgentId,
    includeHistory: Boolean = true,
    segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey> = QuerySegmentBounds.initial(),
    afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey? = null,
    historyLimit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    maxDurableAwaitChildren: Int = DefaultManagerSubagentMaxDurableAwaitChildren,
): ManagerSubagentReadRequest? {
    if (historyLimit !in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        return null
    }
    if (maxDurableAwaitChildren !in 1..DefaultManagerSubagentMaxDurableAwaitChildren) {
        return null
    }
    if (!includeHistory) {
        if (segment.segmentIndex != 0 || segment.segmentStartExclusive != null || afterKeyExclusive != null) {
            return null
        }
    } else {
        val startExclusive = segment.segmentStartExclusive
        if (startExclusive != null && afterKeyExclusive != null && afterKeyExclusive <= startExclusive) {
            return null
        }
    }
    return ManagerSubagentReadRequest(
        parentAgentId = parentAgentId,
        includeHistory = includeHistory,
        historyPage = ManagerSubagentHistoryPageRequest(
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            limit = historyLimit,
        ),
        maxDurableAwaitChildren = maxDurableAwaitChildren,
    )
}

/**
 * One non-required direct-child history row paired with its frozen durable sort key
 * (`activityAt DESC NULLS LAST, agentId DESC`) inside a manager G106 snapshot (§5.4, §6.3).
 */
internal data class ManagerSubagentHistoryItem(
    val projection: AgentProjection,
    val sortKey: DurableSortKey.ActivityAtDescAgentKey,
) {
    init {
        require(!projection.identity.isRoot && projection.identity.parentAgentId != null) {
            "ManagerSubagentHistoryItem requires a direct subagent projection, got ${projection.identity}."
        }
        require(projection.live !is LiveTurnState.Active) {
            "Live Active direct child ${projection.identity.agentId} must be deduplicated into required, not history."
        }
        require(projection.durable.durablePhase != DurablePhase.AwaitPending) {
            "Durable AwaitPending child ${projection.identity.agentId} belongs in required, not history."
        }
        require(DurableSortKey.ActivityAtDescAgentKey.fromDurable(projection.durable) == sortKey) {
            "History item sortKey ($sortKey) must match durable activityAt/agentId of ${projection.identity.agentId}."
        }
    }

    val agentId: AgentId
        get() = projection.identity.agentId
}

/**
 * Stable direct-child durable history slice after §6.3 live deduplication (`required` items removed
 * from [items] while [pageInfo] freezes the exact durable PG keyset cursor and `hasMore` without
 * ever substituting a live `Active` entry as a durable cursor, §5.4).
 */
internal data class ManagerSubagentLiveHistorySlice(
    val parentAgentId: AgentId,
    val segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey>,
    val afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey?,
    val items: List<ManagerSubagentHistoryItem>,
    val pageInfo: QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>,
    val promotedActiveAgentIds: Set<AgentId> = emptySet(),
) {
    init {
        val startExclusive = segment.segmentStartExclusive
        if (startExclusive != null && afterKeyExclusive != null) {
            require(afterKeyExclusive > startExclusive) {
                "afterKeyExclusive ($afterKeyExclusive) must be strictly after segmentStartExclusive ($startExclusive)."
            }
        }
        val rawDurableCount = items.size + promotedActiveAgentIds.size
        require(rawDurableCount <= pageInfo.requestedLimit) {
            "History slice durable count ($rawDurableCount) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        if (pageInfo.hasMore) {
            require(rawDurableCount == pageInfo.requestedLimit) {
                "hasMore == true requires full durable page (${pageInfo.requestedLimit}), got $rawDurableCount."
            }
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seen = HashSet<AgentId>(items.size)
        for (index in items.indices) {
            val item = items[index]
            require(item.projection.identity.parentAgentId == parentAgentId) {
                "History item ${item.agentId} parent mismatch: ${item.projection.identity.parentAgentId} vs $parentAgentId."
            }
            require(seen.add(item.agentId)) {
                "Duplicate history item agentId=${item.agentId}."
            }
            require(item.agentId !in promotedActiveAgentIds) {
                "History item ${item.agentId} overlaps promotedActiveAgentIds."
            }
            if (effectiveAfter != null) {
                require(item.sortKey > effectiveAfter) {
                    "History item sortKey (${item.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(items[index - 1].sortKey < item.sortKey) {
                    "History items must be strictly ordered: ${items[index - 1].sortKey} vs ${item.sortKey}."
                }
            }
        }
    }
}

/**
 * Server-constructed, live-corrected, parent-scoped cross-owner manager G106 snapshot (§4.5, §5.2,
 * §5.4, §6.3).
 *
 * Strictly carries only parent-scoped public projection facts:
 * - [parentIdentity]: immutable parent identity verified under [io.github.stream29.kodex.identity.AgentAction.ListAgents]
 * - [counts]: live-corrected full-parent [DisplaySubagentParentAggregate] (`childCount`, `runningCount`, `durableAwaitCount`)
 * - [required]: complete deduplicated `durable AwaitPending ∪ live Active` direct children of [parentIdentity],
 *   strictly ascending by [AgentId], matching `required.size.toLong() == counts.runningCount`
 * - [history]: optional stable durable history keyset slice strictly disjoint from [required]
 * - [observedAtMs]: authoritative Redis server timestamp of the live observation
 *
 * Never exposes target owner personal watermarks `H`, target owner full `ActiveSet`, unrelated
 * subtrees, internal recovery flags (`turnOpen`, `cancellingHandoffPending`), Redis internal
 * `run_id`, credentials, or owner runtime resources.
 */
internal data class ManagerSubagentSnapshot(
    val parentIdentity: AgentIdentity,
    val counts: DisplaySubagentParentAggregate,
    val required: List<AgentProjection>,
    val history: ManagerSubagentLiveHistorySlice?,
    val observedAtMs: Long,
) {
    init {
        require(observedAtMs >= 0L) { "observedAtMs must be non-negative, got $observedAtMs." }
        require(required.size.toLong() == counts.runningCount) {
            "required size (${required.size}) must equal DisplaySubagentParentAggregate.runningCount (${counts.runningCount})."
        }
        val requiredIds = HashSet<AgentId>(required.size)
        for (index in required.indices) {
            val projection = required[index]
            requireStrictlyDirectChildOf(projection.identity, parentIdentity)
            require(projection.displayRunning) {
                "Required direct child ${projection.identity.agentId} must be durable AwaitPending or live Active."
            }
            val id = projection.identity.agentId
            require(requiredIds.add(id)) { "Duplicate required direct child agentId=$id." }
            if (index > 0) {
                require(required[index - 1].identity.agentId < id) {
                    "required direct children must be strictly ascending by AgentId."
                }
            }
        }
        if (history != null) {
            require(history.parentAgentId == parentIdentity.agentId) {
                "history.parentAgentId (${history.parentAgentId}) != ${parentIdentity.agentId}."
            }
            for (promotedId in history.promotedActiveAgentIds) {
                require(promotedId in requiredIds) {
                    "promotedActiveAgentId $promotedId must appear in required."
                }
            }
            for (item in history.items) {
                requireStrictlyDirectChildOf(item.projection.identity, parentIdentity)
                require(item.agentId !in requiredIds) {
                    "History item ${item.agentId} must be disjoint from required."
                }
            }
        }
    }
}

/** Approved §5.6 scale budget exceeded without silent truncation. */
internal enum class ManagerSubagentBudgetKind {
    DurableAwaitLimitExceeded,
    ParentLiveCandidateLimitExceeded,
    TotalHydratedChildrenLimitExceeded,
}

/** Deterministic fail-closed reason live correction cannot safely produce a consistent snapshot (§3.3, §3.5, §4.5). */
internal sealed interface ManagerSubagentUnavailableReason {
    /** [CloudTurnRecoveryGate.observationStatus] is not [CloudLiveObservationStatus.Active]. */
    data class LiveObservationNotReady(
        val status: CloudLiveObservationStatus,
    ) : ManagerSubagentUnavailableReason

    /** `HLEN watchdog:turn_states` exceeded the bounded §3.3 discovery cap (business Turn admission remains open). */
    data class ObservationCircuitBreakerOpen(
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : ManagerSubagentUnavailableReason

    /** Redis run generation changed or became invalid during the read; escalated to [CloudTurnRecoveryGate]. */
    data class RunGenerationChanged(
        val expectedRunId: RedisServerRunId,
        val observedRunId: RedisServerRunId?,
    ) : ManagerSubagentUnavailableReason

    /** Companion or key-type corruption observed; escalated to [CloudTurnRecoveryGate.reportCompanionCorruption]. */
    data class LiveCompanionCorrupted(
        val reason: LiveTurnCompanionCorruption,
        val agentId: AgentId?,
    ) : ManagerSubagentUnavailableReason

    /**
     * Unsettled PG `cancelling_handoff_pending` obligation cannot be proven active or terminal in
     * Redis; never drops the obligation or fabricates `Idle` (§3.4, §3.5).
     */
    data class PendingCancellingHandoffRecoveryRequired(
        val agentId: AgentId,
        val turnClock: TurnClock,
    ) : ManagerSubagentUnavailableReason

    /**
     * Bounded PG↔Redis reconciliation could not settle provisional/concurrent turn states without
     * guessing `Idle` or inaccurate `runningCount`.
     */
    data class LiveEvidenceUnsettled(
        val unsettledAgentIds: Set<AgentId>,
        val detail: String,
    ) : ManagerSubagentUnavailableReason

    /** Redis observation channel failed closed (excluding coroutine cancellation, which propagates). */
    data class RedisObservationFailed(
        val detail: String,
    ) : ManagerSubagentUnavailableReason
}

/** Outcome of re-verifying real caller + parent identity + `ListAgents` authority before outbound emission (§4.5). */
internal sealed interface ManagerSubagentOutboundAuthorization {
    data class Authorized(
        val scope: ManagerAuthorizedParentScope,
    ) : ManagerSubagentOutboundAuthorization

    data class Revoked(
        val reason: ManagerScopeCloseReason,
    ) : ManagerSubagentOutboundAuthorization
}

/** Outcome of invoking an outbound emitter strictly behind a pre-outbound authorization barrier (§4.5). */
internal sealed interface ManagerSubagentOutboundDelivery<out R> {
    data class Delivered<out R>(
        val value: R,
    ) : ManagerSubagentOutboundDelivery<R>

    data class Revoked(
        val reason: ManagerScopeCloseReason,
    ) : ManagerSubagentOutboundDelivery<Nothing>
}

/**
 * Bound pre-outbound re-verification guard handed to U14 with every [ManagerSubagentReadResult.Ready]
 * (§4.5). Never swallows revocation: re-checks real caller identity, active tenant, parent existence,
 * active non-deleting parent owner, and independent `ListAgents` authority immediately before emission.
 */
internal interface ManagerSubagentOutboundGuard {
    val scope: ManagerAuthorizedParentScope

    suspend fun reverify(): ManagerSubagentOutboundAuthorization

    suspend fun <R> emitIfAuthorized(
        emit: suspend (ManagerSubagentSnapshot) -> R,
    ): ManagerSubagentOutboundDelivery<R>
}

/** Result of executing one server-side cross-owner manager G106 live-corrected snapshot read (§4.5, §5, §6.3). */
internal sealed interface ManagerSubagentReadResult {
    /**
     * Consistent live-corrected parent-scoped snapshot already post-Redis re-verified under
     * `ListAgents`; U14 may additionally invoke [outboundGuard] right before writing outbound bytes.
     */
    data class Ready(
        val scope: ManagerAuthorizedParentScope,
        val generation: LiveObservationGeneration,
        val snapshot: ManagerSubagentSnapshot,
        val outboundGuard: ManagerSubagentOutboundGuard,
    ) : ManagerSubagentReadResult

    /** Caller/owner/tenant changed or deleting, `ListAgents` denied, parent missing, or PG integrity failed. */
    data class Closed(
        val reason: ManagerScopeCloseReason,
    ) : ManagerSubagentReadResult

    /** Parent exceeded approved §5.6 scale budgets; rejected without truncation. */
    data class BudgetExceeded(
        val kind: ManagerSubagentBudgetKind,
        val actualCount: Long,
        val limit: Int,
    ) : ManagerSubagentReadResult

    /** Live observation could not prove a consistent snapshot without guessing `Idle` or counts. */
    data class Unavailable(
        val reason: ManagerSubagentUnavailableReason,
    ) : ManagerSubagentReadResult
}

/**
 * Server-side U13 cross-owner manager G106 reader combining parent-scoped primary RR RO narrow
 * PostgreSQL reads ([ManagerSubagentScope]) with bounded, run-generation-verified Redis live
 * correction ([RedisTurnStoreHandle] + [CloudTurnRecoveryGate]) (§3.3, §4.5, §5, §6.3).
 *
 * Invariants:
 * - Strictly authorizes via independent `AgentAction.ListAgents` through [ManagerSubagentScope];
 *   never equates `Observe`, never borrows Personal G168/H/ActiveSet, and never uses Worker writes.
 * - Always releases the PostgreSQL RR RO connection before touching Redis.
 * - Never probes cold history rows in Redis: intersects only PG `turn_status <> 'parked' OR cancelling_handoff_pending`
 *   direct children and server-discovered `HKEYS watchdog:turn_states` (`HLEN <= 1024`) strictly
 *   filtered to the authorized parent scope.
 * - Handles standalone `p:k -> i:k:0` issuance confirmation, `ProvisionalPending`, unsettled
 *   `cancelling_handoff_pending`, run-generation changes, circuit breaker, and companion corruption
 *   fail-closed without fabricating `Idle` or approximate counts.
 * - Re-verifies real caller + parent identity + `ListAgents` authority after Redis live reads and
 *   exposes an explicit [ManagerSubagentOutboundGuard] / [reverifyOutbound] barrier for U14.
 */
internal class ManagerSubagentReader(
    private val database: PostgresDatabase,
    private val turnStore: RedisTurnStoreHandle,
    private val recoveryGate: CloudTurnRecoveryGate,
    val config: ManagerSubagentReaderConfig = ManagerSubagentReaderConfig(),
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
) {
    /**
     * Executes one live-corrected, parent-scoped manager G106 read for [caller] and [request],
     * releasing PG before Redis observation and re-verifying `ListAgents` authority before returning.
     */
    suspend fun read(
        caller: UserContext,
        request: ManagerSubagentReadRequest,
    ): ManagerSubagentReadResult {
        currentCoroutineContext().ensureActive()
        var pinnedGeneration: LiveObservationGeneration? = null
        var knownServerRedisCandidates: Set<AgentId> = emptySet()
        var lastUnsettledIds: Set<AgentId> = emptySet()
        var lastUnsettledDetail = "Concurrent live state did not settle within ${config.maxReconcilePasses} passes."

        for (pass in 1..config.maxReconcilePasses) {
            currentCoroutineContext().ensureActive()
            // Phase A: Verify ListAgents authority first and capture primary RR RO narrow PG snapshot
            // (connection released before reading global Redis state or exposing gate status).
            val pgOutcome = readAuthorizedDurablePass(
                caller = caller,
                request = request,
                serverCandidateIds = knownServerRedisCandidates,
            )
            val pgPass = when (pgOutcome) {
                is PgDurablePassOutcome.Closed -> return ManagerSubagentReadResult.Closed(pgOutcome.reason)
                is PgDurablePassOutcome.BudgetExceeded -> return ManagerSubagentReadResult.BudgetExceeded(
                    kind = pgOutcome.kind,
                    actualCount = pgOutcome.actualCount,
                    limit = pgOutcome.limit,
                )
                is PgDurablePassOutcome.Ready -> pgOutcome.value
            }

            // Phase B: PG is released. Confirm active Redis run generation before reading live state.
            val currentStatus = recoveryGate.observationStatus.value
            if (currentStatus !is CloudLiveObservationStatus.Active) {
                return ManagerSubagentReadResult.Unavailable(
                    ManagerSubagentUnavailableReason.LiveObservationNotReady(currentStatus),
                )
            }
            val activeGeneration = currentStatus.generation
            val priorGeneration = pinnedGeneration
            if (priorGeneration == null) {
                pinnedGeneration = activeGeneration
            } else if (activeGeneration != priorGeneration) {
                return ManagerSubagentReadResult.Unavailable(
                    ManagerSubagentUnavailableReason.RunGenerationChanged(
                        expectedRunId = priorGeneration.runId,
                        observedRunId = activeGeneration.runId,
                    ),
                )
            }
            verifyRedisRunGenerationContinuous(activeGeneration)?.let { unavailable ->
                return ManagerSubagentReadResult.Unavailable(unavailable)
            }

            val discoveryResult = try {
                turnStore.listRetainedTurnCandidates(config.maxRetainedCandidates)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return failRedisObservation(failure, "listRetainedTurnCandidates")
            }
            val (redisRetainedIds, discoveryObservedAtMs) = when (discoveryResult) {
                is LiveRetainedCandidatesResult.Complete ->
                    discoveryResult.agentIds to discoveryResult.observedAtMs
                is LiveRetainedCandidatesResult.CircuitBreakerTripped -> {
                    recoveryGate.reportObservationCircuitBreaker(
                        generation = activeGeneration,
                        candidateCount = discoveryResult.candidateCount,
                        limit = discoveryResult.limit,
                        observedAtMs = discoveryResult.observedAtMs,
                    )
                    return ManagerSubagentReadResult.Unavailable(
                        ManagerSubagentUnavailableReason.ObservationCircuitBreakerOpen(
                            candidateCount = discoveryResult.candidateCount,
                            limit = discoveryResult.limit,
                            observedAtMs = discoveryResult.observedAtMs,
                        ),
                    )
                }
                is LiveRetainedCandidatesResult.Corrupted -> {
                    recoveryGate.reportCompanionCorruption(discoveryResult.reason)
                    return ManagerSubagentReadResult.Unavailable(
                        ManagerSubagentUnavailableReason.LiveCompanionCorrupted(
                            reason = discoveryResult.reason,
                            agentId = null,
                        ),
                    )
                }
            }

            // Server-side parent-scope intersection for any Redis retained IDs not yet checked in this pass.
            val uncheckedRedisIds = redisRetainedIds - pgPass.childrenById.keys
            if (uncheckedRedisIds.isNotEmpty()) {
                val matchedInParent = filterDirectChildrenInAuthorizedParent(
                    expectedScope = pgPass.scope,
                    candidateIds = uncheckedRedisIds,
                )
                when (matchedInParent) {
                    is ParentIntersectionOutcome.Closed ->
                        return ManagerSubagentReadResult.Closed(matchedInParent.reason)
                    is ParentIntersectionOutcome.Matched -> {
                        if (matchedInParent.childIds.isNotEmpty()) {
                            // A direct child entered Redis after Phase A's PG RR snapshot: re-align in one fresh RR pass.
                            val nextCandidates = LinkedHashSet<AgentId>(
                                pgPass.openOrHandoffById.size + matchedInParent.childIds.size,
                            )
                            nextCandidates.addAll(pgPass.openOrHandoffById.keys)
                            nextCandidates.addAll(redisRetainedIds.intersect(pgPass.childrenById.keys))
                            nextCandidates.addAll(matchedInParent.childIds)
                            knownServerRedisCandidates = nextCandidates
                            lastUnsettledIds = matchedInParent.childIds
                            lastUnsettledDetail =
                                "Direct child(ren) entered Redis live state after PG RR snapshot; re-alignment required."
                            if (pass < config.maxReconcilePasses) {
                                continue
                            }
                            return ManagerSubagentReadResult.Unavailable(
                                ManagerSubagentUnavailableReason.LiveEvidenceUnsettled(
                                    unsettledAgentIds = lastUnsettledIds,
                                    detail = lastUnsettledDetail,
                                ),
                            )
                        }
                    }
                }
            }

            // Targeted live observation strictly on parent-scoped open/handoff or Redis-retained direct children.
            // Cold history rows (!turnOpen && !cancellingHandoffPending && not in HKEYS) are NEVER probed in Redis.
            val matchedRedisDirectIds = redisRetainedIds.intersect(pgPass.childrenById.keys)
            val liveInspectionIds = LinkedHashSet<AgentId>(
                pgPass.openOrHandoffById.size + matchedRedisDirectIds.size,
            ).apply {
                addAll(pgPass.openOrHandoffById.keys)
                addAll(matchedRedisDirectIds)
            }.sortedBy { it.value }

            val liveEval = evaluateParentLiveCandidates(
                generation = activeGeneration,
                liveInspectionIds = liveInspectionIds,
                childrenById = pgPass.childrenById,
                initialObservedAtMs = discoveryObservedAtMs,
            )
            val evaluated = when (liveEval) {
                is LiveEvalOutcome.Unavailable -> return ManagerSubagentReadResult.Unavailable(liveEval.reason)
                is LiveEvalOutcome.NeedsReconcile -> {
                    knownServerRedisCandidates = liveInspectionIds.toSet()
                    lastUnsettledIds = liveEval.unsettledAgentIds
                    lastUnsettledDetail = liveEval.detail
                    if (pass < config.maxReconcilePasses) {
                        continue
                    }
                    return ManagerSubagentReadResult.Unavailable(
                        ManagerSubagentUnavailableReason.LiveEvidenceUnsettled(
                            unsettledAgentIds = lastUnsettledIds,
                            detail = lastUnsettledDetail,
                        ),
                    )
                }
                is LiveEvalOutcome.Resolved -> liveEval
            }

            // Re-verify Redis run-generation continuity after all targeted Redis reads completed.
            verifyRedisRunGenerationContinuous(activeGeneration)?.let { unavailable ->
                return ManagerSubagentReadResult.Unavailable(unavailable)
            }

            // Phase C: Pure composition, exact parent aggregate live correction, and frozen deduplication.
            val built = buildSnapshot(
                pgPass = pgPass,
                activeById = evaluated.activeById,
                observedAtMs = evaluated.maxObservedAtMs,
            )
            val snapshot = when (built) {
                is SnapshotBuildOutcome.Closed -> return ManagerSubagentReadResult.Closed(built.reason)
                is SnapshotBuildOutcome.NeedsReconcile -> {
                    knownServerRedisCandidates = liveInspectionIds.toSet()
                    lastUnsettledIds = built.unsettledAgentIds
                    lastUnsettledDetail = built.detail
                    if (pass < config.maxReconcilePasses) {
                        continue
                    }
                    return ManagerSubagentReadResult.Unavailable(
                        ManagerSubagentUnavailableReason.LiveEvidenceUnsettled(
                            unsettledAgentIds = lastUnsettledIds,
                            detail = lastUnsettledDetail,
                        ),
                    )
                }
                is SnapshotBuildOutcome.Ready -> built.snapshot
            }

            // Mandatory post-Redis / pre-return ListAgents re-verification (§4.5).
            when (val reverified = reverifyOutbound(pgPass.scope)) {
                is ManagerSubagentOutboundAuthorization.Revoked ->
                    return ManagerSubagentReadResult.Closed(reverified.reason)
                is ManagerSubagentOutboundAuthorization.Authorized -> Unit
            }
            if (!recoveryGate.isObservationGenerationValid(activeGeneration)) {
                return ManagerSubagentReadResult.Unavailable(
                    ManagerSubagentUnavailableReason.LiveObservationNotReady(recoveryGate.observationStatus.value),
                )
            }

            val boundScope = pgPass.scope
            val guard = BoundManagerSubagentOutboundGuard(
                reader = this,
                scope = boundScope,
                snapshot = snapshot,
            )
            return ManagerSubagentReadResult.Ready(
                scope = boundScope,
                generation = activeGeneration,
                snapshot = snapshot,
                outboundGuard = guard,
            )
        }

        return ManagerSubagentReadResult.Unavailable(
            ManagerSubagentUnavailableReason.LiveEvidenceUnsettled(
                unsettledAgentIds = lastUnsettledIds,
                detail = lastUnsettledDetail,
            ),
        )
    }

    /**
     * Re-verifies real caller identity, active tenant, parent existence, active non-deleting parent
     * owner, and independent `AgentAction.ListAgents` authority for [scope] right before outbound
     * emission (§4.5).
     */
    suspend fun reverifyOutbound(
        scope: ManagerAuthorizedParentScope,
    ): ManagerSubagentOutboundAuthorization {
        currentCoroutineContext().ensureActive()
        return when (val verified = ManagerSubagentScope.reverifyParentScope(database, scope, dispatcher)) {
            is ManagerSubagentScopeResult.Ready -> ManagerSubagentOutboundAuthorization.Authorized(verified.scope)
            is ManagerSubagentScopeResult.Closed -> ManagerSubagentOutboundAuthorization.Revoked(verified.reason)
        }
    }

    /**
     * Re-verifies real [caller] and [expectedParentIdentity] under independent
     * `AgentAction.ListAgents` authority right before outbound emission (§4.5).
     */
    suspend fun reverifyOutbound(
        caller: UserContext,
        expectedParentIdentity: AgentIdentity,
    ): ManagerSubagentOutboundAuthorization = reverifyOutbound(
        ManagerAuthorizedParentScope(
            caller = caller,
            parentIdentity = expectedParentIdentity,
        ),
    )

    /**
     * Executes [emit] strictly behind a live [reverifyOutbound] authorization barrier for [scope]
     * and [snapshot]; revokes immediately without invoking [emit] if authority drifted (§4.5).
     */
    suspend fun <R> deliverIfAuthorized(
        scope: ManagerAuthorizedParentScope,
        snapshot: ManagerSubagentSnapshot,
        emit: suspend (ManagerSubagentSnapshot) -> R,
    ): ManagerSubagentOutboundDelivery<R> {
        require(snapshot.parentIdentity == scope.parentIdentity) {
            "Snapshot parentIdentity (${snapshot.parentIdentity}) does not match scope (${scope.parentIdentity})."
        }
        return when (val auth = reverifyOutbound(scope)) {
            is ManagerSubagentOutboundAuthorization.Revoked -> ManagerSubagentOutboundDelivery.Revoked(auth.reason)
            is ManagerSubagentOutboundAuthorization.Authorized -> ManagerSubagentOutboundDelivery.Delivered(emit(snapshot))
        }
    }

    private suspend fun verifyRedisRunGenerationContinuous(
        expected: LiveObservationGeneration,
    ): ManagerSubagentUnavailableReason? {
        val status = recoveryGate.observationStatus.value
        if (status !is CloudLiveObservationStatus.Active) {
            return ManagerSubagentUnavailableReason.LiveObservationNotReady(status)
        }
        if (status.generation != expected) {
            return ManagerSubagentUnavailableReason.RunGenerationChanged(
                expectedRunId = expected.runId,
                observedRunId = status.generation.runId,
            )
        }
        val observedRunId = try {
            turnStore.readServerRunId()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            recoveryGate.reportDisconnect()
            return ManagerSubagentUnavailableReason.RedisObservationFailed(
                "readServerRunId failed: ${failure.message ?: failure::class.simpleName}",
            )
        }
        if (observedRunId != expected.runId) {
            try {
                recoveryGate.probeRunGeneration()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recoveryGate.reportDisconnect()
            }
            return ManagerSubagentUnavailableReason.RunGenerationChanged(
                expectedRunId = expected.runId,
                observedRunId = observedRunId,
            )
        }
        if (!recoveryGate.isObservationGenerationValid(expected)) {
            return ManagerSubagentUnavailableReason.LiveObservationNotReady(recoveryGate.observationStatus.value)
        }
        return null
    }

    private fun failRedisObservation(
        failure: Exception,
        operation: String,
    ): ManagerSubagentReadResult.Unavailable {
        if (failure is TurnStoreException || failure is IllegalStateException) {
            recoveryGate.reportDisconnect()
        }
        return ManagerSubagentReadResult.Unavailable(
            ManagerSubagentUnavailableReason.RedisObservationFailed(
                "$operation failed: ${failure.message ?: failure::class.simpleName}",
            ),
        )
    }

    private suspend fun readAuthorizedDurablePass(
        caller: UserContext,
        request: ManagerSubagentReadRequest,
        serverCandidateIds: Set<AgentId>,
    ): PgDurablePassOutcome {
        val result = ManagerSubagentScope.execute(
            database = database,
            caller = caller,
            parentAgentId = request.parentAgentId,
            dispatcher = dispatcher,
        ) { context ->
            readDurablePassInContext(
                context = context,
                request = request,
                serverCandidateIds = serverCandidateIds,
            )
        }
        return when (result) {
            is ManagerSubagentScopeResult.Closed -> PgDurablePassOutcome.Closed(result.reason)
            is ManagerSubagentScopeResult.Ready -> result.value
        }
    }

    private fun readDurablePassInContext(
        context: ManagerSubagentScopeContext,
        request: ManagerSubagentReadRequest,
        serverCandidateIds: Set<AgentId>,
    ): ManagerScopeReadOutcome<PgDurablePassOutcome> {
        val counts = when (val agg = context.readParentAggregate()) {
            is ManagerScopeReadOutcome.Closed -> return ManagerScopeReadOutcome.Closed(agg.reason)
            is ManagerScopeReadOutcome.Ready -> agg.value
        }
        if (counts.durableAwaitCount > request.maxDurableAwaitChildren.toLong()) {
            return ManagerScopeReadOutcome.Ready(
                PgDurablePassOutcome.BudgetExceeded(
                    kind = ManagerSubagentBudgetKind.DurableAwaitLimitExceeded,
                    actualCount = counts.durableAwaitCount,
                    limit = request.maxDurableAwaitChildren,
                ),
            )
        }

        val durableAwaitIds = readAllDurableAwaitIdsInContext(
            context = context,
            expectedCount = counts.durableAwaitCount,
            maxCount = request.maxDurableAwaitChildren,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)

        val openOrHandoffResult = readAllOpenOrHandoffInContext(
            context = context,
            maxCount = config.maxParentLiveCandidates,
        )
        val openOrHandoffById = when (openOrHandoffResult) {
            is OpenOrHandoffReadOutcome.Corrupted ->
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            is OpenOrHandoffReadOutcome.BudgetExceeded ->
                return ManagerScopeReadOutcome.Ready(
                    PgDurablePassOutcome.BudgetExceeded(
                        kind = ManagerSubagentBudgetKind.ParentLiveCandidateLimitExceeded,
                        actualCount = openOrHandoffResult.observedCount,
                        limit = config.maxParentLiveCandidates,
                    ),
                )
            is OpenOrHandoffReadOutcome.Ready -> openOrHandoffResult.byId
        }
        if (openOrHandoffById.size.toLong() > counts.childCount) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }

        val historySlice = if (!request.includeHistory) {
            null
        } else {
            when (val slice = context.readHistorySlice(request.historyPage)) {
                is ManagerScopeReadOutcome.Closed -> return ManagerScopeReadOutcome.Closed(slice.reason)
                is ManagerScopeReadOutcome.Ready -> slice.value
            }
        }
        if (historySlice != null) {
            val expectedHistoryTotal = counts.childCount - counts.durableAwaitCount
            if (historySlice.entries.isNotEmpty() && expectedHistoryTotal <= 0L) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            if (historySlice.segment.segmentIndex == 0 &&
                historySlice.afterKeyExclusive == null &&
                !historySlice.pageInfo.hasMore &&
                historySlice.entries.size.toLong() != expectedHistoryTotal
            ) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }

        val idsToHydrate = LinkedHashSet<AgentId>(
            durableAwaitIds.size +
                openOrHandoffById.size +
                (historySlice?.entries?.size ?: 0) +
                serverCandidateIds.size,
        )
        idsToHydrate.addAll(durableAwaitIds)
        idsToHydrate.addAll(openOrHandoffById.keys)
        historySlice?.let { idsToHydrate.addAll(it.orderedAgentIds) }
        idsToHydrate.addAll(serverCandidateIds)

        if (idsToHydrate.size > ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS) {
            return ManagerScopeReadOutcome.Ready(
                PgDurablePassOutcome.BudgetExceeded(
                    kind = ManagerSubagentBudgetKind.TotalHydratedChildrenLimitExceeded,
                    actualCount = idsToHydrate.size.toLong(),
                    limit = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
                ),
            )
        }

        val childrenById = hydrateDirectChildrenChunkedInContext(context, idsToHydrate)
            ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)

        for (awaitId in durableAwaitIds) {
            val snapshot = childrenById[awaitId]
                ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (snapshot.durable.durablePhase != DurablePhase.AwaitPending) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }
        for ((candidateId, candidate) in openOrHandoffById) {
            val snapshot = childrenById[candidateId]
                ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (snapshot.committedTurn != candidate.committedTurn ||
                snapshot.durable.head.revertClock != candidate.revertClock
            ) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }
        if (historySlice != null) {
            for (entry in historySlice.entries) {
                val snapshot = childrenById[entry.id]
                    ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
                if (snapshot.durable.durablePhase == DurablePhase.AwaitPending) {
                    return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
                }
                if (DurableSortKey.ActivityAtDescAgentKey.fromDurable(snapshot.durable) != entry.sortKey) {
                    return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
                }
            }
        }

        return ManagerScopeReadOutcome.Ready(
            PgDurablePassOutcome.Ready(
                PgDurablePass(
                    scope = context.scope,
                    counts = counts,
                    durableAwaitIds = durableAwaitIds,
                    openOrHandoffById = openOrHandoffById,
                    historySlice = historySlice,
                    childrenById = childrenById,
                ),
            ),
        )
    }

    private fun readAllDurableAwaitIdsInContext(
        context: ManagerSubagentScopeContext,
        expectedCount: Long,
        maxCount: Int,
    ): List<AgentId>? {
        if (expectedCount == 0L) return emptyList()
        val collected = ArrayList<AgentId>(expectedCount.toInt().coerceAtMost(maxCount))
        var cursor: AgentId? = null
        while (true) {
            val remaining = maxCount - collected.size
            if (remaining <= 0) return null
            val pageLimit = remaining.coerceAtMost(ProjectionCoverageBudgets.MAX_PAGE_SIZE)
            val slice = when (
                val outcome = context.readDurableAwaitSlice(
                    afterAgentIdExclusive = cursor,
                    limit = pageLimit,
                )
            ) {
                is ManagerScopeReadOutcome.Closed -> return null
                is ManagerScopeReadOutcome.Ready -> outcome.value
            }
            collected.addAll(slice.agentIds)
            if (!slice.hasMore) break
            cursor = slice.tailAgentIdInclusive ?: return null
        }
        if (collected.size.toLong() != expectedCount) return null
        return collected
    }

    private fun readAllOpenOrHandoffInContext(
        context: ManagerSubagentScopeContext,
        maxCount: Int,
    ): OpenOrHandoffReadOutcome {
        val collected = LinkedHashMap<AgentId, ManagerDirectChildTurnCandidate>()
        var cursor: AgentId? = null
        while (true) {
            val remaining = maxCount - collected.size
            val pageLimit = remaining.coerceAtMost(ProjectionCoverageBudgets.MAX_PAGE_SIZE)
            val slice = when (
                val outcome = context.readOpenOrHandoffCandidates(
                    afterAgentIdExclusive = cursor,
                    limit = pageLimit,
                )
            ) {
                is ManagerScopeReadOutcome.Closed -> return OpenOrHandoffReadOutcome.Corrupted
                is ManagerScopeReadOutcome.Ready -> outcome.value
            }
            for (candidate in slice.candidates) {
                if (collected.put(candidate.agentId, candidate) != null) {
                    return OpenOrHandoffReadOutcome.Corrupted
                }
            }
            if (!slice.hasMore) break
            if (collected.size >= maxCount) {
                return OpenOrHandoffReadOutcome.BudgetExceeded(observedCount = collected.size.toLong() + 1L)
            }
            cursor = slice.tailAgentIdInclusive ?: return OpenOrHandoffReadOutcome.Corrupted
        }
        return OpenOrHandoffReadOutcome.Ready(collected)
    }

    private fun hydrateDirectChildrenChunkedInContext(
        context: ManagerSubagentScopeContext,
        agentIds: Set<AgentId>,
    ): Map<AgentId, ManagerScopedAgentSnapshot>? {
        if (agentIds.isEmpty()) return emptyMap()
        val hydrated = LinkedHashMap<AgentId, ManagerScopedAgentSnapshot>(agentIds.size)
        val sortedIds = agentIds.sortedBy { it.value }
        for (chunk in sortedIds.chunked(ManagerMaxDirectChildLookupIds)) {
            val batch = when (val outcome = context.readDirectChildrenByIds(LinkedHashSet(chunk))) {
                is ManagerScopeReadOutcome.Closed -> return null
                is ManagerScopeReadOutcome.Ready -> outcome.value
            }
            for ((childId, snapshot) in batch) {
                if (hydrated.put(childId, snapshot) != null) return null
            }
        }
        return hydrated
    }

    private suspend fun filterDirectChildrenInAuthorizedParent(
        expectedScope: ManagerAuthorizedParentScope,
        candidateIds: Set<AgentId>,
    ): ParentIntersectionOutcome {
        if (candidateIds.isEmpty()) return ParentIntersectionOutcome.Matched(emptySet())
        val result = ManagerSubagentScope.execute(
            database = database,
            caller = expectedScope.caller,
            parentAgentId = expectedScope.parentAgentId,
            dispatcher = dispatcher,
        ) { context ->
            if (context.scope != expectedScope) {
                return@execute ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ParentMissingOrOwnerDeleting)
            }
            val matched = LinkedHashSet<AgentId>()
            for (chunk in candidateIds.sortedBy { it.value }.chunked(ManagerMaxDirectChildLookupIds)) {
                val batch = when (val outcome = context.readDirectChildrenByIds(LinkedHashSet(chunk))) {
                    is ManagerScopeReadOutcome.Closed -> return@execute ManagerScopeReadOutcome.Closed(outcome.reason)
                    is ManagerScopeReadOutcome.Ready -> outcome.value
                }
                matched.addAll(batch.keys)
            }
            ManagerScopeReadOutcome.Ready(matched.toSet())
        }
        return when (result) {
            is ManagerSubagentScopeResult.Closed -> ParentIntersectionOutcome.Closed(result.reason)
            is ManagerSubagentScopeResult.Ready -> ParentIntersectionOutcome.Matched(result.value)
        }
    }

    private suspend fun evaluateParentLiveCandidates(
        generation: LiveObservationGeneration,
        liveInspectionIds: List<AgentId>,
        childrenById: Map<AgentId, ManagerScopedAgentSnapshot>,
        initialObservedAtMs: Long,
    ): LiveEvalOutcome {
        val activeById = LinkedHashMap<AgentId, LiveTurnState.Active>()
        val unsettledIds = LinkedHashSet<AgentId>()
        var maxObservedAtMs = initialObservedAtMs
        var unsettledDetail = "Live turn observation unsettled."

        for (batch in liveInspectionIds.chunked(config.liveObservationBatchSize)) {
            currentCoroutineContext().ensureActive()
            if (!recoveryGate.isObservationGenerationValid(generation)) {
                return LiveEvalOutcome.Unavailable(
                    ManagerSubagentUnavailableReason.LiveObservationNotReady(recoveryGate.observationStatus.value),
                )
            }
            val obsMap = try {
                turnStore.inspectLiveTurnObservations(batch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is TurnStoreException || failure is IllegalStateException) {
                    recoveryGate.reportDisconnect()
                }
                return LiveEvalOutcome.Unavailable(
                    ManagerSubagentUnavailableReason.RedisObservationFailed(
                        "inspectLiveTurnObservations failed: ${failure.message ?: failure::class.simpleName}",
                    ),
                )
            }
            if (!recoveryGate.isObservationGenerationValid(generation)) {
                return LiveEvalOutcome.Unavailable(
                    ManagerSubagentUnavailableReason.LiveObservationNotReady(recoveryGate.observationStatus.value),
                )
            }

            for (agentId in batch) {
                val child = childrenById[agentId]
                    ?: return LiveEvalOutcome.Unavailable(
                        ManagerSubagentUnavailableReason.LiveEvidenceUnsettled(
                            unsettledAgentIds = setOf(agentId),
                            detail = "Missing PG snapshot for parent-scoped live candidate $agentId.",
                        ),
                    )
                val snapshot = obsMap[agentId]
                if (snapshot == null) {
                    unsettledIds.add(agentId)
                    unsettledDetail = "Redis observation map omitted parent-scoped candidate $agentId."
                    continue
                }
                if (snapshot.observedAtMs > maxObservedAtMs) {
                    maxObservedAtMs = snapshot.observedAtMs
                }
                val companionCheck = snapshot.companionCheck
                if (companionCheck is LiveTurnCompanionCheck.Corrupted) {
                    recoveryGate.reportCompanionCorruption(companionCheck.reason, agentId)
                    return LiveEvalOutcome.Unavailable(
                        ManagerSubagentUnavailableReason.LiveCompanionCorrupted(
                            reason = companionCheck.reason,
                            agentId = agentId,
                        ),
                    )
                }

                when (val resolved = resolveSingleCandidate(agentId, child.committedTurn, snapshot)) {
                    is CandidateResolution.Active -> {
                        activeById[agentId] = resolved.state
                    }
                    CandidateResolution.ProvenTerminalIdle -> Unit
                    is CandidateResolution.Corrupted -> {
                        recoveryGate.reportCompanionCorruption(resolved.reason, agentId)
                        return LiveEvalOutcome.Unavailable(
                            ManagerSubagentUnavailableReason.LiveCompanionCorrupted(
                                reason = resolved.reason,
                                agentId = agentId,
                            ),
                        )
                    }
                    is CandidateResolution.RecoveryRequired -> {
                        return LiveEvalOutcome.Unavailable(
                            ManagerSubagentUnavailableReason.PendingCancellingHandoffRecoveryRequired(
                                agentId = agentId,
                                turnClock = resolved.turnClock,
                            ),
                        )
                    }
                    is CandidateResolution.Unsettled -> {
                        unsettledIds.add(agentId)
                        unsettledDetail = resolved.detail
                    }
                    is CandidateResolution.RedisFailed -> {
                        return LiveEvalOutcome.Unavailable(
                            ManagerSubagentUnavailableReason.RedisObservationFailed(resolved.detail),
                        )
                    }
                }
            }
        }

        return if (unsettledIds.isNotEmpty()) {
            LiveEvalOutcome.NeedsReconcile(
                unsettledAgentIds = unsettledIds.toSet(),
                detail = unsettledDetail,
            )
        } else {
            LiveEvalOutcome.Resolved(
                activeById = activeById,
                maxObservedAtMs = maxObservedAtMs,
            )
        }
    }

    private suspend fun resolveSingleCandidate(
        agentId: AgentId,
        pg: CommittedPgTurn,
        snapshot: LiveTurnObservationSnapshot,
    ): CandidateResolution = when (val resolution = snapshot.resolveWith(pg, previousConfirmed = null)) {
        is LiveTurnResolution.Corrupted -> CandidateResolution.Corrupted(resolution.reason)
        is LiveTurnResolution.RecoveryRequired -> CandidateResolution.RecoveryRequired(resolution.turnClock)
        is LiveTurnResolution.ConfirmIssuedRequired -> {
            val confirmed = try {
                turnStore.confirmLiveTurnIssued(
                    agentId = agentId,
                    pg = pg,
                    previousConfirmed = null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is TurnStoreException || failure is IllegalStateException) {
                    recoveryGate.reportDisconnect()
                }
                return CandidateResolution.RedisFailed(
                    "confirmLiveTurnIssued($agentId) failed: ${failure.message ?: failure::class.simpleName}",
                )
            }
            when (confirmed) {
                is LiveTurnConfirmResult.Confirmed -> CandidateResolution.Active(confirmed.liveState)
                is LiveTurnConfirmResult.AlreadyIssued -> CandidateResolution.Active(confirmed.liveState)
                is LiveTurnConfirmResult.Corrupted -> CandidateResolution.Corrupted(confirmed.reason)
                LiveTurnConfirmResult.NotFound,
                is LiveTurnConfirmResult.Rejected,
                -> CandidateResolution.Unsettled(
                    "Standalone issuance confirmation for $agentId did not confirm (${confirmed::class.simpleName}).",
                )
            }
        }
        is LiveTurnResolution.Resolved -> when (val state = resolution.state) {
            is LiveTurnState.Active -> CandidateResolution.Active(state)
            is LiveTurnState.Idle -> {
                if (!pg.turnOpen && !pg.cancellingHandoffPending && snapshot.isCleanlyAbsentForRecovery()) {
                    CandidateResolution.ProvenTerminalIdle
                } else {
                    CandidateResolution.Unsettled(
                        "Candidate $agentId not cleanly terminal (turnOpen=${pg.turnOpen}, " +
                            "cancellingHandoffPending=${pg.cancellingHandoffPending}, " +
                            "redisAbsent=${snapshot.isCleanlyAbsentForRecovery()}).",
                    )
                }
            }
        }
        LiveTurnResolution.RefreshPgRequired -> CandidateResolution.Unsettled(
            "Redis issued turn for $agentId is ahead of PG committedTurnClock=${pg.turnClock}.",
        )
        LiveTurnResolution.FallbackRequired -> CandidateResolution.Unsettled(
            "PG turn_status<>'parked' for $agentId lacked matching live turn in Redis.",
        )
        is LiveTurnResolution.ProvisionalPending -> CandidateResolution.Unsettled(
            "Candidate $agentId holds uncommitted provisional turn p:${resolution.turnClock.value}.",
        )
    }

    private fun buildSnapshot(
        pgPass: PgDurablePass,
        activeById: Map<AgentId, LiveTurnState.Active>,
        observedAtMs: Long,
    ): SnapshotBuildOutcome {
        val parentIdentity = pgPass.scope.parentIdentity
        val projectionsById = LinkedHashMap<AgentId, AgentProjection>(pgPass.childrenById.size)
        val activeProjections = ArrayList<AgentProjection>(activeById.size)

        val neededIds = LinkedHashSet<AgentId>(
            pgPass.durableAwaitIds.size + activeById.size + (pgPass.historySlice?.entries?.size ?: 0),
        )
        neededIds.addAll(pgPass.durableAwaitIds)
        neededIds.addAll(activeById.keys)
        pgPass.historySlice?.let { neededIds.addAll(it.orderedAgentIds) }

        for (childId in neededIds) {
            val child = pgPass.childrenById[childId]
                ?: return SnapshotBuildOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            val liveState: LiveTurnState = activeById[childId] ?: run {
                if (child.turnOpen || child.cancellingHandoffPending) {
                    return SnapshotBuildOutcome.NeedsReconcile(
                        unsettledAgentIds = setOf(childId),
                        detail = "Cannot infer Idle for $childId while PG turnOpen=${child.turnOpen} " +
                            "or cancellingHandoffPending=${child.cancellingHandoffPending}.",
                    )
                }
                LiveTurnState.Idle(child.committedTurnClock)
            }
            val composed = composeAgentProjection(
                durable = child.durable,
                live = IdentifiedLiveTurnState(identity = child.identity, state = liveState),
            )
            val projection = when (composed) {
                is AgentProjectionMergeResult.Accepted -> composed.projection
                is AgentProjectionMergeResult.Rejected ->
                    return SnapshotBuildOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            projectionsById[childId] = projection
            if (liveState is LiveTurnState.Active) {
                activeProjections.add(projection)
            }
        }

        val correctedCounts = when (
            val corrected = applySubagentParentLiveCorrection(
                parentAgentId = parentIdentity.agentId,
                durableAggregate = pgPass.counts,
                activeSet = activeProjections,
                aligned = true,
            )
        ) {
            is AlignedAggregateResult.Exact -> corrected.value
            is AlignedAggregateResult.Unaligned ->
                return SnapshotBuildOutcome.NeedsReconcile(
                    unsettledAgentIds = activeById.keys,
                    detail = "Direct-child aggregate live correction unaligned: ${corrected.reason}.",
                )
        }

        val requiredIdSet = LinkedHashSet<AgentId>(pgPass.durableAwaitIds.size + activeById.size)
        requiredIdSet.addAll(pgPass.durableAwaitIds)
        requiredIdSet.addAll(activeById.keys)
        val requiredProjections = requiredIdSet
            .sortedBy { it.value }
            .map { id ->
                projectionsById[id]
                    ?: return SnapshotBuildOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }

        val history = pgPass.historySlice?.let { rawHistory ->
            val promoted = LinkedHashSet<AgentId>()
            val items = ArrayList<ManagerSubagentHistoryItem>(rawHistory.entries.size)
            for (entry in rawHistory.entries) {
                if (entry.id in requiredIdSet) {
                    promoted.add(entry.id)
                    continue
                }
                val projection = projectionsById[entry.id]
                    ?: return SnapshotBuildOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
                items.add(
                    ManagerSubagentHistoryItem(
                        projection = projection,
                        sortKey = entry.sortKey,
                    ),
                )
            }
            ManagerSubagentLiveHistorySlice(
                parentAgentId = parentIdentity.agentId,
                segment = rawHistory.segment,
                afterKeyExclusive = rawHistory.afterKeyExclusive,
                items = items,
                pageInfo = rawHistory.pageInfo,
                promotedActiveAgentIds = promoted.toSet(),
            )
        }

        return SnapshotBuildOutcome.Ready(
            ManagerSubagentSnapshot(
                parentIdentity = parentIdentity,
                counts = correctedCounts,
                required = requiredProjections,
                history = history,
                observedAtMs = observedAtMs,
            ),
        )
    }
}

private class BoundManagerSubagentOutboundGuard(
    private val reader: ManagerSubagentReader,
    override val scope: ManagerAuthorizedParentScope,
    private val snapshot: ManagerSubagentSnapshot,
) : ManagerSubagentOutboundGuard {
    override suspend fun reverify(): ManagerSubagentOutboundAuthorization =
        reader.reverifyOutbound(scope)

    override suspend fun <R> emitIfAuthorized(
        emit: suspend (ManagerSubagentSnapshot) -> R,
    ): ManagerSubagentOutboundDelivery<R> =
        reader.deliverIfAuthorized(scope = scope, snapshot = snapshot, emit = emit)
}

private data class PgDurablePass(
    val scope: ManagerAuthorizedParentScope,
    val counts: DurableSubagentParentAggregate,
    val durableAwaitIds: List<AgentId>,
    val openOrHandoffById: Map<AgentId, ManagerDirectChildTurnCandidate>,
    val historySlice: ManagerSubagentHistorySlice?,
    val childrenById: Map<AgentId, ManagerScopedAgentSnapshot>,
)

private sealed interface PgDurablePassOutcome {
    data class Ready(val value: PgDurablePass) : PgDurablePassOutcome
    data class Closed(val reason: ManagerScopeCloseReason) : PgDurablePassOutcome
    data class BudgetExceeded(
        val kind: ManagerSubagentBudgetKind,
        val actualCount: Long,
        val limit: Int,
    ) : PgDurablePassOutcome
}

private sealed interface OpenOrHandoffReadOutcome {
    data class Ready(val byId: Map<AgentId, ManagerDirectChildTurnCandidate>) : OpenOrHandoffReadOutcome
    data class BudgetExceeded(val observedCount: Long) : OpenOrHandoffReadOutcome
    data object Corrupted : OpenOrHandoffReadOutcome
}

private sealed interface ParentIntersectionOutcome {
    data class Matched(val childIds: Set<AgentId>) : ParentIntersectionOutcome
    data class Closed(val reason: ManagerScopeCloseReason) : ParentIntersectionOutcome
}

private sealed interface LiveEvalOutcome {
    data class Resolved(
        val activeById: Map<AgentId, LiveTurnState.Active>,
        val maxObservedAtMs: Long,
    ) : LiveEvalOutcome

    data class NeedsReconcile(
        val unsettledAgentIds: Set<AgentId>,
        val detail: String,
    ) : LiveEvalOutcome

    data class Unavailable(
        val reason: ManagerSubagentUnavailableReason,
    ) : LiveEvalOutcome
}

private sealed interface CandidateResolution {
    data class Active(val state: LiveTurnState.Active) : CandidateResolution
    data object ProvenTerminalIdle : CandidateResolution
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : CandidateResolution
    data class RecoveryRequired(val turnClock: TurnClock) : CandidateResolution
    data class Unsettled(val detail: String) : CandidateResolution
    data class RedisFailed(val detail: String) : CandidateResolution
}

private sealed interface SnapshotBuildOutcome {
    data class Ready(val snapshot: ManagerSubagentSnapshot) : SnapshotBuildOutcome
    data class Closed(val reason: ManagerScopeCloseReason) : SnapshotBuildOutcome
    data class NeedsReconcile(
        val unsettledAgentIds: Set<AgentId>,
        val detail: String,
    ) : SnapshotBuildOutcome
}

private fun requireStrictlyDirectChildOf(
    child: AgentIdentity,
    parent: AgentIdentity,
) {
    require(
        child.tenantId == parent.tenantId &&
            child.ownerUserId == parent.ownerUserId &&
            child.rootAgentId == parent.rootAgentId &&
            child.parentAgentId == parent.agentId,
    ) {
        "Direct child $child does not strictly belong to authorized parent $parent."
    }
}
