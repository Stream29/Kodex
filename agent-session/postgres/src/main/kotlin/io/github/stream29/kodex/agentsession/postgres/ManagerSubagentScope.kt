package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.PostgresRunnerKind
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.identity.AgentAccessDecision
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.review
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant as JavaInstant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/** Maximum bounded ID batch per SQL `ANY(?)` query for parent-scoped manager direct-child reads. */
public const val ManagerDirectChildReadBatchSize: Int = 128

/** Maximum server-side live candidate IDs accepted per manager parent-scoped snapshot read. */
public const val ManagerMaxServerLiveCandidatesPerRead: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE

/** Maximum direct-child IDs accepted per standalone [ManagerSubagentScopeContext.readDirectChildrenByIds] call. */
public const val ManagerMaxDirectChildLookupIds: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE

/**
 * Deterministic fail-closed reason why a cross-owner manager G106 parent-scoped read or
 * authorization re-verification closed its output (§4.5).
 */
public enum class ManagerScopeCloseReason {
    /** Bound thread/coroutine `currentUser` or `originalAgentCaller` did not match the requested caller. */
    CallerUnboundOrDrifted,

    /** Caller user or tenant is missing, `deleting_at IS NOT NULL`, or caller `tenant_role` drifted. */
    CallerInactiveOrRoleChanged,

    /** Caller lacks independent [AgentAction.ListAgents] authority for the parent owner (never equates [AgentAction.Observe]). */
    ListAgentsDenied,

    /** Target parent is absent in caller's tenant, or target parent's owner/tenant is missing or `deleting_at IS NOT NULL`. */
    ParentMissingOrOwnerDeleting,

    /** Parent/child rows failed structural, hierarchy, ten-value phase, or `child_count` integrity checks. */
    ScopeDataCorrupted,
}

/**
 * Authoritative parent scope verified inside a primary `REPEATABLE READ READ ONLY` snapshot under
 * [AgentAction.ListAgents] (§4.5).
 *
 * Carries strictly the verified [caller] and immutable [parentIdentity]; never carries target owner
 * personal watermarks (`H`), target owner `ActiveSet`, target owner secrets, or unrelated agents.
 */
public data class ManagerAuthorizedParentScope(
    public val caller: UserContext,
    public val parentIdentity: AgentIdentity,
) {
    public val parentAgentId: AgentId
        get() = parentIdentity.agentId

    public val tenantId: TenantId
        get() = parentIdentity.tenantId

    public val isCrossOwner: Boolean
        get() = parentIdentity.ownerUserId != caller.userId
}

/**
 * One parent-scoped durable direct-child snapshot (`AgentRead(D, committedTurnClock)`) paired with
 * independent PostgreSQL turn/handoff proof ([committedTurn]) read in the same primary RR RO
 * snapshot (§1.3, §4.5, §5.3).
 *
 * Keeps [committedTurn] (`turnOpen`, `cancellingHandoffPending`) strictly separate from [durable]
 * (`D`) and never fabricates live `Active` or `Idle` state from `!turnOpen`.
 */
public data class ManagerScopedAgentSnapshot(
    public val read: AgentRead,
    public val committedTurn: CommittedPgTurn,
) {
    init {
        require(!read.identity.isRoot && read.identity.parentAgentId != null) {
            "ManagerScopedAgentSnapshot requires a direct subagent identity, got ${read.identity}."
        }
        require(read.committedTurnClock == committedTurn.turnClock) {
            "ManagerScopedAgentSnapshot turnClock mismatch: read=${read.committedTurnClock}, " +
                "committedTurn=${committedTurn.turnClock}."
        }
    }

    public val identity: AgentIdentity
        get() = read.identity

    public val agentId: AgentId
        get() = read.identity.agentId

    public val parentAgentId: AgentId
        get() = requireNotNull(read.identity.parentAgentId)

    public val durable: DurableAgentState
        get() = read.durable

    public val committedTurnClock: TurnClock
        get() = read.committedTurnClock

    public val turnOpen: Boolean
        get() = committedTurn.turnOpen

    public val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/**
 * One server-discovered direct child of the authorized parent with `turn_status <> 'parked'` or
 * `cancelling_handoff_pending = true` in the primary RR RO snapshot (§3.3, §4.5).
 */
public data class ManagerDirectChildTurnCandidate(
    public val agentId: AgentId,
    public val revertClock: RevertClock,
    public val committedTurn: CommittedPgTurn,
) {
    init {
        require(committedTurn.turnOpen || committedTurn.cancellingHandoffPending) {
            "ManagerDirectChildTurnCandidate requires turnOpen or cancellingHandoffPending for $agentId."
        }
    }
}

/**
 * Bounded, ascending-`AgentId` slice of durable `await_pending` direct children strictly inside one
 * authorized parent scope (hitting M4 partial index `idx_agents_subagent_await`, §6.3, M4).
 */
public data class ManagerDirectChildAwaitSlice(
    public val parentAgentId: AgentId,
    public val afterAgentIdExclusive: AgentId?,
    public val agentIds: List<AgentId>,
    public val hasMore: Boolean,
    public val tailAgentIdInclusive: AgentId?,
    public val requestedLimit: Int,
) {
    init {
        validateManagerPageLimit("awaitLimit", requestedLimit)
        require(agentIds.size <= requestedLimit) {
            "ManagerDirectChildAwaitSlice size (${agentIds.size}) exceeds requestedLimit ($requestedLimit)."
        }
        validateStrictlyAscendingAgentIds(agentIds, afterAgentIdExclusive)
        require(agentIds.lastOrNull() == tailAgentIdInclusive) {
            "tailAgentIdInclusive ($tailAgentIdInclusive) must match last agentId (${agentIds.lastOrNull()})."
        }
        if (hasMore) {
            require(agentIds.size == requestedLimit) {
                "hasMore == true requires full page ($requestedLimit), got ${agentIds.size}."
            }
        }
    }
}

/**
 * Bounded, ascending-`AgentId` slice of parent-scoped direct children with `turn_status <> 'parked'` or
 * `cancelling_handoff_pending` (`LIMIT + 1`, no `OFFSET`), supplying server-bounded live-merge
 * candidates without consulting target owner's full `ActiveSet` or trusting client input (§4.5).
 */
public data class ManagerDirectChildLiveCandidateSlice(
    public val parentAgentId: AgentId,
    public val afterAgentIdExclusive: AgentId?,
    public val candidates: List<ManagerDirectChildTurnCandidate>,
    public val hasMore: Boolean,
    public val tailAgentIdInclusive: AgentId?,
    public val requestedLimit: Int,
) {
    init {
        validateManagerPageLimit("openOrHandoffLimit", requestedLimit)
        require(candidates.size <= requestedLimit) {
            "ManagerDirectChildLiveCandidateSlice size (${candidates.size}) exceeds requestedLimit ($requestedLimit)."
        }
        validateStrictlyAscendingAgentIds(candidates.map(ManagerDirectChildTurnCandidate::agentId), afterAgentIdExclusive)
        require(candidates.lastOrNull()?.agentId == tailAgentIdInclusive) {
            "tailAgentIdInclusive ($tailAgentIdInclusive) must match last candidate (${candidates.lastOrNull()?.agentId})."
        }
        if (hasMore) {
            require(candidates.size == requestedLimit) {
                "hasMore == true requires full page ($requestedLimit), got ${candidates.size}."
            }
        }
    }

    public val agentIds: List<AgentId>
        get() = candidates.map(ManagerDirectChildTurnCandidate::agentId)
}

/**
 * Validated stable durable direct-child history keyset page request for manager G106
 * (`activity_at DESC NULLS LAST, agent_id DESC`, excluding `durable_phase = 'await_pending'`, §5.4, M4).
 */
public data class ManagerSubagentHistoryPageRequest(
    public val segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey? = null,
    public val limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
) {
    init {
        validateManagerHistoryBounds(segment, afterKeyExclusive, limit)
    }

    public val effectiveAfterExclusive: DurableSortKey.ActivityAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive
}

/**
 * Bounded, strictly ordered direct-child durable history slice inside an authorized parent scope
 * (`activity_at DESC NULLS LAST, agent_id DESC`, `LIMIT + 1`, zero `OFFSET`, §5.4, M4).
 */
public data class ManagerSubagentHistorySlice(
    public val parentAgentId: AgentId,
    public val segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey>,
    public val afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey?,
    public val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>,
    public val pageInfo: QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>,
) {
    init {
        validateManagerHistoryBounds(segment, afterKeyExclusive, pageInfo.requestedLimit)
        require(entries.size <= pageInfo.requestedLimit) {
            "ManagerSubagentHistorySlice size (${entries.size}) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seen = HashSet<AgentId>(entries.size)
        for (index in entries.indices) {
            val entry = entries[index]
            require(entry.id == entry.sortKey.agentId) {
                "History entry id (${entry.id}) must match sortKey.agentId (${entry.sortKey.agentId})."
            }
            require(seen.add(entry.id)) {
                "ManagerSubagentHistorySlice contains duplicate agentId=${entry.id}."
            }
            if (effectiveAfter != null) {
                require(entry.sortKey > effectiveAfter) {
                    "History sortKey (${entry.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(entries[index - 1].sortKey < entry.sortKey) {
                    "History entries must be strictly ordered: ${entries[index - 1].sortKey} vs ${entry.sortKey}."
                }
            }
        }
        require(entries.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last entry " +
                "(${entries.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(entries.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${entries.size}."
            }
        }
    }

    public val orderedAgentIds: List<AgentId>
        get() = entries.map(QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>::id)
}

/**
 * Composite parent-scoped manager G106 durable read request executed inside one primary
 * `REPEATABLE READ READ ONLY` snapshot (§4.5, §5.4, §6.3, M4).
 *
 * [serverLiveCandidateIds] accepts only server-side bounded candidate IDs (`<= 200`, never
 * client-supplied active sets); the SQL query strictly intersects them against direct children of
 * the authorized parent and discards all out-of-scope IDs.
 */
public data class ManagerSubagentSnapshotRequest(
    public val historyPage: ManagerSubagentHistoryPageRequest = ManagerSubagentHistoryPageRequest(),
    public val awaitAfterAgentIdExclusive: AgentId? = null,
    public val awaitLimit: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE,
    public val openOrHandoffAfterAgentIdExclusive: AgentId? = null,
    public val openOrHandoffLimit: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE,
    public val serverLiveCandidateIds: Set<AgentId> = emptySet(),
) {
    init {
        validateManagerPageLimit("awaitLimit", awaitLimit)
        validateManagerPageLimit("openOrHandoffLimit", openOrHandoffLimit)
        require(serverLiveCandidateIds.size <= ManagerMaxServerLiveCandidatesPerRead) {
            "serverLiveCandidateIds size (${serverLiveCandidateIds.size}) exceeds max " +
                "$ManagerMaxServerLiveCandidatesPerRead."
        }
    }
}

/**
 * Bounded parent-scoped manager G106 durable snapshot captured in one primary `REPEATABLE READ
 * READ ONLY` transaction (§4.5, §5.4, §6.3, M4).
 *
 * Contains only direct-child facts strictly inside [scope]:
 * - [counts]: authoritative `(childCount, durableAwaitCount)` for the parent
 * - [durableAwait]: bounded ascending-ID slice of durable `await_pending` direct children
 * - [history]: bounded keyset slice of non-await direct children (`activityAt DESC NULLS LAST, agentId DESC`)
 * - [openOrHandoff]: bounded ascending-ID slice of direct children with `turn_status <> 'parked' OR cancelling_handoff_pending`
 * - [verifiedServerLiveCandidateIds]: subset of requested server-side live candidate IDs proven to
 *   be direct children of [scope.parentAgentId] (ascending ID order)
 * - [childrenById]: exact same-snapshot `AgentRead(D, committedTurnClock)` + `CommittedPgTurn` for
 *   every child referenced in [durableAwait], [history], [openOrHandoff], and
 *   [verifiedServerLiveCandidateIds]
 *
 * Never carries target owner personal `H`, target owner full `ActiveSet`, unrelated agents,
 * credentials, or fabricated live `Active`/`Idle` state.
 */
public data class ManagerSubagentDurableSnapshot(
    public val scope: ManagerAuthorizedParentScope,
    public val counts: DurableSubagentParentAggregate,
    public val durableAwait: ManagerDirectChildAwaitSlice,
    public val history: ManagerSubagentHistorySlice,
    public val openOrHandoff: ManagerDirectChildLiveCandidateSlice,
    public val verifiedServerLiveCandidateIds: List<AgentId>,
    public val childrenById: Map<AgentId, ManagerScopedAgentSnapshot>,
) {
    init {
        require(durableAwait.parentAgentId == scope.parentAgentId) {
            "durableAwait parentAgentId mismatch: ${durableAwait.parentAgentId} vs ${scope.parentAgentId}."
        }
        require(history.parentAgentId == scope.parentAgentId) {
            "history parentAgentId mismatch: ${history.parentAgentId} vs ${scope.parentAgentId}."
        }
        require(openOrHandoff.parentAgentId == scope.parentAgentId) {
            "openOrHandoff parentAgentId mismatch: ${openOrHandoff.parentAgentId} vs ${scope.parentAgentId}."
        }
        validateStrictlyAscendingAgentIds(verifiedServerLiveCandidateIds, afterAgentIdExclusive = null)
        for ((childId, child) in childrenById) {
            require(childId == child.agentId) {
                "childrenById key ($childId) must match snapshot agentId (${child.agentId})."
            }
            require(
                child.identity.tenantId == scope.parentIdentity.tenantId &&
                    child.identity.ownerUserId == scope.parentIdentity.ownerUserId &&
                    child.identity.rootAgentId == scope.parentIdentity.rootAgentId &&
                    child.identity.parentAgentId == scope.parentAgentId,
            ) {
                "Child $childId does not belong strictly to authorized parent scope ${scope.parentIdentity}."
            }
        }
    }

    /**
     * Deduplicated ascending-ID set of all server-proven direct children in this snapshot eligible
     * for subsequent bounded Redis live observation by upper cross-process merge layers.
     */
    public val liveMergeCandidateIds: List<AgentId>
        get() = childrenById.keys.sortedBy { it.value }
}

/** Outcome of one parent-scoped operation inside [ManagerSubagentScopeContext]. */
public sealed interface ManagerScopeReadOutcome<out T> {
    public data class Ready<out T>(
        public val value: T,
    ) : ManagerScopeReadOutcome<T>

    public data class Closed(
        public val reason: ManagerScopeCloseReason,
    ) : ManagerScopeReadOutcome<Nothing>
}

/** Result of executing an authorized manager parent-scoped snapshot or verification (§4.5). */
public sealed interface ManagerSubagentScopeResult<out T> {
    public data class Ready<out T>(
        public val scope: ManagerAuthorizedParentScope,
        public val value: T,
    ) : ManagerSubagentScopeResult<T>

    /** Authorization failed, caller/owner/tenant changed or deleting, or data integrity failed; close output immediately. */
    public data class Closed(
        public val reason: ManagerScopeCloseReason,
    ) : ManagerSubagentScopeResult<Nothing>
}

/** Callback run inside an already-verified primary `REPEATABLE READ READ ONLY` manager parent scope. */
public fun interface ManagerSubagentScopeReader<out T> {
    public fun read(context: ManagerSubagentScopeContext): ManagerScopeReadOutcome<T>
}

/**
 * Same-connection primary `REPEATABLE READ READ ONLY` read context bound strictly to one verified
 * [ManagerAuthorizedParentScope] (§4.5, §5.4, §6.3, M4).
 *
 * Never opens/commits/rolls back transactions, never reads owner watermarks `H`, never borrows
 * personal `ActiveSet`, never calls `READ COMMITTED` live-binding helpers, and scopes every SQL
 * predicate strictly to `(scope.parentIdentity.tenantId, scope.parentIdentity.ownerUserId,
 * scope.parentIdentity.rootAgentId, scope.parentIdentity.agentId)`.
 */
public class ManagerSubagentScopeContext internal constructor(
    public val connection: Connection,
    public val scope: ManagerAuthorizedParentScope,
) {
    /** Reads authoritative direct-child `(childCount, durableAwaitCount)` strictly for [scope]. */
    public fun readParentAggregate(): ManagerScopeReadOutcome<DurableSubagentParentAggregate> {
        val counts = readManagerParentAggregateOrNull(connection, scope.parentIdentity)
            ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        return ManagerScopeReadOutcome.Ready(counts)
    }

    /**
     * Reads one bounded ascending-ID slice of durable `await_pending` direct children strictly
     * under [scope] (hitting M4 `idx_agents_subagent_await`).
     */
    public fun readDurableAwaitSlice(
        afterAgentIdExclusive: AgentId? = null,
        limit: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE,
    ): ManagerScopeReadOutcome<ManagerDirectChildAwaitSlice> {
        validateManagerPageLimit("awaitLimit", limit)
        val slice = readManagerDirectAwaitSliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            afterAgentIdExclusive = afterAgentIdExclusive,
            limit = limit,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        return ManagerScopeReadOutcome.Ready(slice)
    }

    /**
     * Reads one bounded durable direct-child history keyset slice (`activity_at DESC NULLS LAST,
     * agent_id DESC`, excluding `await_pending`, hitting M4 `idx_agents_subagent_history`).
     */
    public fun readHistorySlice(
        request: ManagerSubagentHistoryPageRequest = ManagerSubagentHistoryPageRequest(),
    ): ManagerScopeReadOutcome<ManagerSubagentHistorySlice> {
        val slice = readManagerHistorySliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            request = request,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        return ManagerScopeReadOutcome.Ready(slice)
    }

    /**
     * Reads one bounded ascending-ID slice of direct children with `turn_status <> 'parked' OR
     * cancelling_handoff_pending` strictly under [scope], supplying server-scoped PG live
     * candidates without consulting owner `ActiveSet` or client hints.
     */
    public fun readOpenOrHandoffCandidates(
        afterAgentIdExclusive: AgentId? = null,
        limit: Int = ProjectionCoverageBudgets.MAX_PAGE_SIZE,
    ): ManagerScopeReadOutcome<ManagerDirectChildLiveCandidateSlice> {
        validateManagerPageLimit("openOrHandoffLimit", limit)
        val slice = readManagerOpenOrHandoffSliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            afterAgentIdExclusive = afterAgentIdExclusive,
            limit = limit,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        return ManagerScopeReadOutcome.Ready(slice)
    }

    /**
     * Reads exact same-snapshot `AgentRead(D, committedTurnClock)` + `CommittedPgTurn` for the
     * bounded [agentIds] (`<= 200`), strictly intersected against direct children of [scope].
     *
     * Any ID outside [scope] (unrelated agents, other parents, grandchildren, cross-owner, deleted)
     * is excluded server-side and never returned.
     */
    public fun readDirectChildrenByIds(
        agentIds: Set<AgentId>,
    ): ManagerScopeReadOutcome<Map<AgentId, ManagerScopedAgentSnapshot>> {
        require(agentIds.size <= ManagerMaxDirectChildLookupIds) {
            "Manager direct-child lookup size (${agentIds.size}) exceeds max $ManagerMaxDirectChildLookupIds."
        }
        if (agentIds.isEmpty()) {
            return ManagerScopeReadOutcome.Ready(emptyMap())
        }
        val snapshots = readManagerDirectChildrenBatchOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            agentIds = agentIds,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        return ManagerScopeReadOutcome.Ready(snapshots)
    }

    /**
     * Executes the complete parent-scoped manager G106 durable snapshot (counts + durable await +
     * stable history keyset + PG open/handoff candidates + server-filtered live candidates + exact
     * `D + CommittedPgTurn` rows) inside this exact primary RR RO snapshot.
     */
    public fun readSnapshot(
        request: ManagerSubagentSnapshotRequest = ManagerSubagentSnapshotRequest(),
    ): ManagerScopeReadOutcome<ManagerSubagentDurableSnapshot> {
        val counts = readManagerParentAggregateOrNull(connection, scope.parentIdentity)
            ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        val durableAwait = readManagerDirectAwaitSliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            afterAgentIdExclusive = request.awaitAfterAgentIdExclusive,
            limit = request.awaitLimit,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        val history = readManagerHistorySliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            request = request.historyPage,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        val openOrHandoff = readManagerOpenOrHandoffSliceOrNull(
            connection = connection,
            parent = scope.parentIdentity,
            afterAgentIdExclusive = request.openOrHandoffAfterAgentIdExclusive,
            limit = request.openOrHandoffLimit,
        ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)

        if (durableAwait.afterAgentIdExclusive == null && !durableAwait.hasMore &&
            durableAwait.agentIds.size.toLong() != counts.durableAwaitCount
        ) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }
        if (durableAwait.agentIds.size.toLong() > counts.durableAwaitCount) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }
        val expectedHistoryCount = counts.childCount - counts.durableAwaitCount
        if (history.pageInfo.tailKeyInclusive != null && expectedHistoryCount <= 0L) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }
        if (history.segment.segmentIndex == 0 && history.afterKeyExclusive == null &&
            !history.pageInfo.hasMore && history.entries.size.toLong() != expectedHistoryCount
        ) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }
        if (openOrHandoff.candidates.size.toLong() > counts.childCount) {
            return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }

        val idsToHydrate = LinkedHashSet<AgentId>(
            durableAwait.agentIds.size +
                history.entries.size +
                openOrHandoff.candidates.size +
                request.serverLiveCandidateIds.size,
        )
        idsToHydrate.addAll(durableAwait.agentIds)
        idsToHydrate.addAll(history.orderedAgentIds)
        idsToHydrate.addAll(openOrHandoff.agentIds)
        idsToHydrate.addAll(request.serverLiveCandidateIds)

        val childrenById = if (idsToHydrate.isEmpty()) {
            emptyMap()
        } else {
            readManagerDirectChildrenBatchOrNull(
                connection = connection,
                parent = scope.parentIdentity,
                agentIds = idsToHydrate,
            ) ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
        }

        for (awaitId in durableAwait.agentIds) {
            val snapshot = childrenById[awaitId]
                ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (snapshot.durable.durablePhase != DurablePhase.AwaitPending) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }
        for (entry in history.entries) {
            val snapshot = childrenById[entry.id]
                ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (snapshot.durable.durablePhase == DurablePhase.AwaitPending) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            if (DurableSortKey.ActivityAtDescAgentKey.fromDurable(snapshot.durable) != entry.sortKey) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }
        for (candidate in openOrHandoff.candidates) {
            val snapshot = childrenById[candidate.agentId]
                ?: return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (snapshot.committedTurn != candidate.committedTurn ||
                snapshot.durable.head.revertClock != candidate.revertClock
            ) {
                return ManagerScopeReadOutcome.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
        }

        val verifiedLiveIds = if (request.serverLiveCandidateIds.isEmpty()) {
            emptyList()
        } else {
            request.serverLiveCandidateIds.filter { it in childrenById }.sortedBy { it.value }
        }

        return ManagerScopeReadOutcome.Ready(
            ManagerSubagentDurableSnapshot(
                scope = scope,
                counts = counts,
                durableAwait = durableAwait,
                history = history,
                openOrHandoff = openOrHandoff,
                verifiedServerLiveCandidateIds = verifiedLiveIds,
                childrenById = childrenById,
            ),
        )
    }
}

/**
 * Narrow primary `REPEATABLE READ READ ONLY` snapshot reader for cross-owner manager G106
 * subagent reads (§4.5, §5.3, §5.4, §6.3, M4).
 *
 * Invariants:
 * - Verifies original caller identity, tenant, independent [AgentAction.ListAgents] authorization
 *   (never equating [AgentAction.Observe] and never impersonating [AgentAction.Personal]), active
 *   non-deleting caller/owner/tenant, and exact parent identity BEFORE reading any direct child.
 * - Runs strictly on a primary `REPEATABLE READ READ ONLY` PostgreSQL connection; never calls
 *   `READ COMMITTED` `readLiveProjectionBindings`, never borrows `PersonalQuerySnapshot`, never
 *   reads target owner `H` or full `ActiveSet`, never reads legacy nine-value `catalog_frontier`,
 *   and never fabricates live state from `!turnOpen`.
 * - Closes output immediately on authorization drift, owner/tenant deletion, missing parent, or
 *   structural/count integrity mismatch.
 */
public object ManagerSubagentScope {
    /**
     * Verifies primary RR RO isolation, caller/owner/tenant liveness, and [AgentAction.ListAgents]
     * authorization on [parentAgentId] inside the caller's open [connection].
     */
    public fun verifyParentScope(
        connection: Connection,
        caller: UserContext,
        parentAgentId: AgentId,
    ): ManagerSubagentScopeResult<ManagerAuthorizedParentScope> =
        verifyManagerParentListAgentsScope(
            connection = connection,
            caller = caller,
            parentAgentId = parentAgentId,
        )

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [verifyParentScope]. */
    public suspend fun verifyParentScope(
        database: PostgresDatabase,
        caller: UserContext,
        parentAgentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): ManagerSubagentScopeResult<ManagerAuthorizedParentScope> {
        currentCoroutineContext().ensureActive()
        preflightManagerCallerListAgents(caller)?.let { return ManagerSubagentScopeResult.Closed(it) }
        return withManagerPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            verifyParentScope(connection, caller, parentAgentId)
        }
    }

    /**
     * Re-verifies an existing [ManagerAuthorizedParentScope] inside [connection] (e.g. before
     * emitting an outbound post-live-merge G106 response), closing output if caller role/liveness,
     * parent existence, owner liveness, or [AgentAction.ListAgents] authority changed (§4.5).
     */
    public fun reverifyParentScope(
        connection: Connection,
        expected: ManagerAuthorizedParentScope,
    ): ManagerSubagentScopeResult<ManagerAuthorizedParentScope> =
        when (val verified = verifyParentScope(connection, expected.caller, expected.parentAgentId)) {
            is ManagerSubagentScopeResult.Closed -> verified
            is ManagerSubagentScopeResult.Ready -> {
                if (verified.scope != expected) {
                    ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ParentMissingOrOwnerDeleting)
                } else {
                    verified
                }
            }
        }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [reverifyParentScope]. */
    public suspend fun reverifyParentScope(
        database: PostgresDatabase,
        expected: ManagerAuthorizedParentScope,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): ManagerSubagentScopeResult<ManagerAuthorizedParentScope> {
        currentCoroutineContext().ensureActive()
        preflightManagerCallerListAgents(expected.caller)?.let { return ManagerSubagentScopeResult.Closed(it) }
        return withManagerPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            reverifyParentScope(connection, expected)
        }
    }

    /**
     * Verifies [AgentAction.ListAgents] authority on [parentAgentId] inside the caller's open
     * primary `REPEATABLE READ READ ONLY` [connection], then executes [reader] strictly within that
     * verified parent scope.
     */
    public fun <T> execute(
        connection: Connection,
        caller: UserContext,
        parentAgentId: AgentId,
        reader: ManagerSubagentScopeReader<T>,
    ): ManagerSubagentScopeResult<T> {
        val verified = verifyManagerParentListAgentsScope(connection, caller, parentAgentId)
        val scope = when (verified) {
            is ManagerSubagentScopeResult.Closed -> return verified
            is ManagerSubagentScopeResult.Ready -> verified.scope
        }
        val context = ManagerSubagentScopeContext(
            connection = connection,
            scope = scope,
        )
        val outcome = reader.read(context)
        check(!connection.isClosed && !connection.autoCommit) {
            "ManagerSubagentScopeReader must keep the caller's primary REPEATABLE READ READ ONLY transaction active."
        }
        return when (outcome) {
            is ManagerScopeReadOutcome.Ready -> ManagerSubagentScopeResult.Ready(
                scope = scope,
                value = outcome.value,
            )
            is ManagerScopeReadOutcome.Closed -> ManagerSubagentScopeResult.Closed(outcome.reason)
        }
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [execute]. */
    public suspend fun <T> execute(
        database: PostgresDatabase,
        caller: UserContext,
        parentAgentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        reader: ManagerSubagentScopeReader<T>,
    ): ManagerSubagentScopeResult<T> {
        currentCoroutineContext().ensureActive()
        preflightManagerCallerListAgents(caller)?.let { return ManagerSubagentScopeResult.Closed(it) }
        return withManagerPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            execute(
                connection = connection,
                caller = caller,
                parentAgentId = parentAgentId,
                reader = reader,
            )
        }
    }

    /**
     * Executes one complete parent-scoped manager G106 durable snapshot on the caller's open
     * primary `REPEATABLE READ READ ONLY` [connection].
     */
    public fun readSnapshot(
        connection: Connection,
        caller: UserContext,
        parentAgentId: AgentId,
        request: ManagerSubagentSnapshotRequest = ManagerSubagentSnapshotRequest(),
    ): ManagerSubagentScopeResult<ManagerSubagentDurableSnapshot> = execute(
        connection = connection,
        caller = caller,
        parentAgentId = parentAgentId,
    ) { context ->
        context.readSnapshot(request)
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction to run [readSnapshot]. */
    public suspend fun readSnapshot(
        database: PostgresDatabase,
        caller: UserContext,
        parentAgentId: AgentId,
        request: ManagerSubagentSnapshotRequest = ManagerSubagentSnapshotRequest(),
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): ManagerSubagentScopeResult<ManagerSubagentDurableSnapshot> = execute(
        database = database,
        caller = caller,
        parentAgentId = parentAgentId,
        dispatcher = dispatcher,
    ) { context ->
        context.readSnapshot(request)
    }
}

private suspend fun <T> withManagerPrimaryRepeatableReadOnly(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    block: (Connection) -> T,
): T {
    currentCoroutineContext().ensureActive()
    return database.suspendTransaction(
        isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
        dispatcher = dispatcher,
    ) {
        val jdbc = connection.connection as Connection
        block(jdbc)
    }
}

private fun preflightManagerCallerListAgents(caller: UserContext): ManagerScopeCloseReason? {
    val boundCaller = currentUserOrNull()
    if (boundCaller != null) {
        if (boundCaller != caller || originalAgentCaller() != caller) {
            return ManagerScopeCloseReason.CallerUnboundOrDrifted
        }
    }
    if (reviewAgentAccess(caller, AgentAction.ListAgents) == AgentScope.None) {
        return ManagerScopeCloseReason.ListAgentsDenied
    }
    return null
}

private fun verifyManagerParentListAgentsScope(
    connection: Connection,
    caller: UserContext,
    parentAgentId: AgentId,
): ManagerSubagentScopeResult<ManagerAuthorizedParentScope> {
    check(!connection.isClosed) {
        "Manager subagent scope read requires an open JDBC connection."
    }
    check(!connection.autoCommit) {
        "Manager subagent scope read requires an active primary REPEATABLE READ READ ONLY transaction (autoCommit is true)."
    }
    preflightManagerCallerListAgents(caller)?.let { return ManagerSubagentScopeResult.Closed(it) }

    connection.prepareStatement(VerifyManagerPrimaryRrRoAndParentScopeSql).use { stmt ->
        stmt.setString(1, caller.tenantId.value)
        stmt.setString(2, caller.userId.value)
        stmt.setInt(3, parentAgentId.value)
        stmt.setString(4, caller.tenantId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) {
                "Expected primary REPEATABLE READ READ ONLY manager scope verification row."
            }
            val isolation = rows.getString(1)
            val readOnly = rows.getString(2)
            val inRecovery = rows.getBoolean(3)
            val recoveryWasNull = rows.wasNull()
            check(isolation == "repeatable read" && readOnly == "on") {
                "Manager subagent scope read requires a REPEATABLE READ READ ONLY transaction " +
                    "(got transaction_isolation='$isolation', transaction_read_only='$readOnly')."
            }
            check(!recoveryWasNull && !inRecovery) {
                "Manager subagent scope read requires a primary PostgreSQL connection (pg_is_in_recovery=$inRecovery)."
            }

            val rawCallerRole = rows.getString(4)
                ?: return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.CallerInactiveOrRoleChanged)
            val liveCallerRole = parseManagerTenantRoleOrNull(rawCallerRole)
                ?: return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.CallerInactiveOrRoleChanged)
            if (liveCallerRole != caller.role) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.CallerInactiveOrRoleChanged)
            }
            val liveCaller = UserContext(
                userId = caller.userId,
                tenantId = caller.tenantId,
                role = liveCallerRole,
            )

            val rawParentTenantId = rows.getString(5)
            val rawOwnerUserId = rows.getString(6)
            val rawParentId = rows.getInt(7)
            val parentIdNull = rows.wasNull()
            val rawRootId = rows.getInt(8)
            val rootIdNull = rows.wasNull()
            val rawGrandParentIdValue = rows.getInt(9)
            val grandParentIdNull = rows.wasNull()
            val rawSessionType = rows.getString(10)
            val archivedAt = rows.readManagerNullableInstant(11)
            val rawChildCount = rows.getLong(12)
            val childCountNull = rows.wasNull()
            val rawOwnerRole = rows.getString(13)

            if (rawParentTenantId == null || rawOwnerUserId == null || parentIdNull || rawOwnerRole == null) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ParentMissingOrOwnerDeleting)
            }
            if (rawParentTenantId != caller.tenantId.value || rawParentId != parentAgentId.value) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            val liveOwnerRole = parseManagerTenantRoleOrNull(rawOwnerRole)
                ?: return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            val liveOwner = try {
                UserContext(
                    userId = UserId(rawOwnerUserId),
                    tenantId = TenantId(rawParentTenantId),
                    role = liveOwnerRole,
                )
            } catch (_: IllegalArgumentException) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }

            val accessReview = review(liveCaller, AgentAction.ListAgents, liveOwner)
            if (accessReview.decision != AgentAccessDecision.Allowed) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ListAgentsDenied)
            }

            if (rootIdNull || rawSessionType == null || childCountNull || rawChildCount < 0L) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            val parentIdentity = try {
                AgentIdentity(
                    tenantId = liveOwner.tenantId,
                    ownerUserId = liveOwner.userId,
                    agentId = AgentId(rawParentId),
                    rootAgentId = AgentId(rawRootId),
                    parentAgentId = if (grandParentIdNull) null else AgentId(rawGrandParentIdValue),
                )
            } catch (_: IllegalArgumentException) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }
            val sessionType = AgentSessionType.entries.firstOrNull { it.wireName == rawSessionType }
                ?: return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            if (!isConsistentSessionType(parentIdentity, sessionType, archivedAt)) {
                return ManagerSubagentScopeResult.Closed(ManagerScopeCloseReason.ScopeDataCorrupted)
            }

            val scope = ManagerAuthorizedParentScope(
                caller = liveCaller,
                parentIdentity = parentIdentity,
            )
            return ManagerSubagentScopeResult.Ready(scope = scope, value = scope)
        }
    }
}

private fun readManagerParentAggregateOrNull(
    connection: Connection,
    parent: AgentIdentity,
): DurableSubagentParentAggregate? {
    connection.prepareStatement(SelectManagerParentDirectChildCountsSql).use { stmt ->
        stmt.setInt(1, parent.agentId.value)
        stmt.setString(2, parent.tenantId.value)
        stmt.setString(3, parent.ownerUserId.value)
        stmt.setInt(4, parent.rootAgentId.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            val storedChildCount = rows.getLong(1)
            if (rows.wasNull() || storedChildCount < 0L) return null
            val totalChildCount = rows.getLong(2)
            if (rows.wasNull() || totalChildCount < 0L) return null
            val validChildCount = rows.getLong(3)
            if (rows.wasNull() || validChildCount < 0L) return null
            val awaitChildCount = rows.getLong(4)
            if (rows.wasNull() || awaitChildCount < 0L) return null
            if (rows.next()) return null
            if (totalChildCount != validChildCount ||
                storedChildCount != totalChildCount ||
                awaitChildCount > totalChildCount
            ) {
                return null
            }
            return if (totalChildCount == 0L) {
                DurableSubagentParentAggregate.Zero
            } else {
                DurableSubagentParentAggregate(
                    childCount = totalChildCount,
                    durableAwaitCount = awaitChildCount,
                )
            }
        }
    }
}

private fun readManagerDirectAwaitSliceOrNull(
    connection: Connection,
    parent: AgentIdentity,
    afterAgentIdExclusive: AgentId?,
    limit: Int,
): ManagerDirectChildAwaitSlice? {
    val afterClause = if (afterAgentIdExclusive != null) "\n  AND a.agent_id > ?" else ""
    val sql = """
        SELECT a.agent_id
        FROM agents AS a
        WHERE a.tenant_id = ?
          AND a.owner_user_id = ?
          AND a.root_agent_id = ?
          AND a.parent_agent_id = ?
          AND a.parent_agent_id IS NOT NULL
          AND a.session_type = 'Subagent'
          AND a.archived_at IS NULL
          AND a.durable_phase = '${DurablePhase.AwaitPending.wireName}'$afterClause
        ORDER BY a.agent_id ASC
        LIMIT ?
    """.trimIndent()
    val fetched = ArrayList<AgentId>(limit + 1)
    connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, parent.tenantId.value)
        stmt.setString(param++, parent.ownerUserId.value)
        stmt.setInt(param++, parent.rootAgentId.value)
        stmt.setInt(param++, parent.agentId.value)
        afterAgentIdExclusive?.let { stmt.setInt(param++, it.value) }
        stmt.setInt(param, limit + 1)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (fetched.size > limit) return null
                val rawId = rows.getInt(1)
                if (rows.wasNull() || rawId < 0) return null
                fetched.add(AgentId(rawId))
            }
        }
    }
    val hasMore = fetched.size > limit
    val ids = if (hasMore) fetched.subList(0, limit).toList() else fetched.toList()
    return try {
        ManagerDirectChildAwaitSlice(
            parentAgentId = parent.agentId,
            afterAgentIdExclusive = afterAgentIdExclusive,
            agentIds = ids,
            hasMore = hasMore,
            tailAgentIdInclusive = ids.lastOrNull(),
            requestedLimit = limit,
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun readManagerHistorySliceOrNull(
    connection: Connection,
    parent: AgentIdentity,
    request: ManagerSubagentHistoryPageRequest,
): ManagerSubagentHistorySlice? {
    val effectiveAfter = request.effectiveAfterExclusive
    val keysetClause = managerActivityKeysetPredicateSql(effectiveAfter)
    val sql = """
        SELECT a.agent_id, a.activity_at
        FROM agents AS a
        WHERE a.tenant_id = ?
          AND a.owner_user_id = ?
          AND a.root_agent_id = ?
          AND a.parent_agent_id = ?
          AND a.parent_agent_id IS NOT NULL
          AND a.session_type = 'Subagent'
          AND a.archived_at IS NULL
          AND a.durable_phase <> '${DurablePhase.AwaitPending.wireName}'
          AND a.durable_phase IN ($ManagerNonAwaitDurablePhasesSql)$keysetClause
        ORDER BY a.activity_at DESC NULLS LAST, a.agent_id DESC
        LIMIT ?
    """.trimIndent()
    val fetched = ArrayList<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>(request.limit + 1)
    connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, parent.tenantId.value)
        stmt.setString(param++, parent.ownerUserId.value)
        stmt.setInt(param++, parent.rootAgentId.value)
        stmt.setInt(param++, parent.agentId.value)
        param = stmt.bindManagerActivityKeyset(param, effectiveAfter)
        stmt.setInt(param, request.limit + 1)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (fetched.size > request.limit) return null
                val rawId = rows.getInt(1)
                if (rows.wasNull() || rawId < 0) return null
                val agentId = AgentId(rawId)
                val activityAt = rows.readManagerNullableInstant(2)
                fetched.add(
                    QueryPrefixEntry(
                        id = agentId,
                        sortKey = DurableSortKey.ActivityAtDescAgentKey(
                            activityAt = activityAt,
                            agentId = agentId,
                        ),
                    ),
                )
            }
        }
    }
    val hasMore = fetched.size > request.limit
    val entries = if (hasMore) fetched.subList(0, request.limit).toList() else fetched.toList()
    return try {
        ManagerSubagentHistorySlice(
            parentAgentId = parent.agentId,
            segment = request.segment,
            afterKeyExclusive = request.afterKeyExclusive,
            entries = entries,
            pageInfo = QueryPageInfo(
                hasMore = hasMore,
                tailKeyInclusive = entries.lastOrNull()?.sortKey,
                requestedLimit = request.limit,
            ),
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun readManagerOpenOrHandoffSliceOrNull(
    connection: Connection,
    parent: AgentIdentity,
    afterAgentIdExclusive: AgentId?,
    limit: Int,
): ManagerDirectChildLiveCandidateSlice? {
    val afterClause = if (afterAgentIdExclusive != null) "\n  AND a.agent_id > ?" else ""
    val sql = """
        SELECT
            a.agent_id,
            a.revert_clock,
            a.turn_clock,
            a.turn_status,
            a.cancelling_handoff_pending
        FROM agents AS a
        WHERE a.tenant_id = ?
          AND a.owner_user_id = ?
          AND a.root_agent_id = ?
          AND a.parent_agent_id = ?
          AND a.parent_agent_id IS NOT NULL
          AND a.session_type = 'Subagent'
          AND a.archived_at IS NULL
          AND (a.turn_status <> 'parked' OR a.cancelling_handoff_pending)$afterClause
        ORDER BY a.agent_id ASC
        LIMIT ?
    """.trimIndent()
    val fetched = ArrayList<ManagerDirectChildTurnCandidate>(limit + 1)
    connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, parent.tenantId.value)
        stmt.setString(param++, parent.ownerUserId.value)
        stmt.setInt(param++, parent.rootAgentId.value)
        stmt.setInt(param++, parent.agentId.value)
        afterAgentIdExclusive?.let { stmt.setInt(param++, it.value) }
        stmt.setInt(param, limit + 1)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (fetched.size > limit) return null
                val rawId = rows.getInt(1)
                if (rows.wasNull() || rawId < 0) return null
                val rawRevertClock = rows.getLong(2)
                if (rows.wasNull()) return null
                val rawTurnClock = rows.getLong(3)
                if (rows.wasNull()) return null
                val rawTurnStatus = rows.getString(4)
                val cancellingHandoffPending = rows.getBoolean(5)
                if (rows.wasNull()) return null
                val candidate = try {
                    val childAgentId = AgentId(rawId)
                    val turnClock = TurnClock(rawTurnClock)
                    val turnStatus = parsePostgresTurnStatus(rawTurnStatus, turnClock, childAgentId)
                    ManagerDirectChildTurnCandidate(
                        agentId = childAgentId,
                        revertClock = RevertClock(rawRevertClock),
                        committedTurn = CommittedPgTurn(
                            turnClock = turnClock,
                            turnOpen = turnStatus != TurnStatus.Parked,
                            cancellingHandoffPending = cancellingHandoffPending,
                        ),
                    )
                } catch (_: IllegalArgumentException) {
                    return null
                } catch (_: IllegalStateException) {
                    return null
                }
                fetched.add(candidate)
            }
        }
    }
    val hasMore = fetched.size > limit
    val candidates = if (hasMore) fetched.subList(0, limit).toList() else fetched.toList()
    return try {
        ManagerDirectChildLiveCandidateSlice(
            parentAgentId = parent.agentId,
            afterAgentIdExclusive = afterAgentIdExclusive,
            candidates = candidates,
            hasMore = hasMore,
            tailAgentIdInclusive = candidates.lastOrNull()?.agentId,
            requestedLimit = limit,
        )
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun readManagerDirectChildrenBatchOrNull(
    connection: Connection,
    parent: AgentIdentity,
    agentIds: Set<AgentId>,
): Map<AgentId, ManagerScopedAgentSnapshot>? {
    val results = LinkedHashMap<AgentId, ManagerScopedAgentSnapshot>(agentIds.size)
    val sortedIds = agentIds.sortedBy { it.value }
    for (chunk in sortedIds.chunked(ManagerDirectChildReadBatchSize)) {
        val chunkSet = chunk.toHashSet()
        val idArray = connection.createArrayOf("integer", chunk.map { it.value }.toTypedArray())
        try {
            connection.prepareStatement(SelectManagerScopedDirectChildrenByIdsSql).use { stmt ->
                stmt.setString(1, parent.tenantId.value)
                stmt.setString(2, parent.ownerUserId.value)
                stmt.setInt(3, parent.rootAgentId.value)
                stmt.setInt(4, parent.agentId.value)
                stmt.setArray(5, idArray)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val snapshot = rows.decodeManagerDirectChildSnapshotOrNull(parent) ?: return null
                        val childId = snapshot.agentId
                        if (childId !in chunkSet) return null
                        if (results.put(childId, snapshot) != null) return null
                    }
                }
            }
        } finally {
            runCatching { idArray.free() }
        }
    }
    return results
}

private fun ResultSet.decodeManagerDirectChildSnapshotOrNull(
    parent: AgentIdentity,
): ManagerScopedAgentSnapshot? = try {
    val rawTenantId = getString(1) ?: return null
    val rawOwnerUserId = getString(2) ?: return null
    val rawAgentId = getInt(3)
    if (wasNull()) return null
    val rawRootAgentId = getInt(4)
    if (wasNull()) return null
    val rawParentAgentId = getInt(5)
    if (wasNull()) return null
    if (rawTenantId != parent.tenantId.value ||
        rawOwnerUserId != parent.ownerUserId.value ||
        rawRootAgentId != parent.rootAgentId.value ||
        rawParentAgentId != parent.agentId.value
    ) {
        return null
    }
    val durableVersion = getLong(6)
    if (wasNull()) return null
    val rawRevertClock = getLong(7)
    if (wasNull()) return null
    val headCommitIndex = getLong(8)
    if (wasNull() || headCommitIndex < 0L) return null
    val rawDurablePhase = getString(9) ?: return null
    val hasPendingAsk = getBoolean(10)
    if (wasNull()) return null
    val name = getString(11)
    val rawCwdEnvironment = getString(12) ?: return null
    val rawCwdPath = getString(13) ?: return null
    val rawRunnerKind = getString(14) ?: return null
    val acpClientConfigId = getString(15)
    val createdAt = readManagerNullableInstant(16)
    val updatedAt = readManagerNullableInstant(17)
    val activityAt = readManagerNullableInstant(18)
    val rawSessionType = getString(19) ?: return null
    val archivedAt = readManagerNullableInstant(20)
    val childCount = getLong(21)
    if (wasNull()) return null
    val rawTurnClock = getLong(22)
    if (wasNull()) return null
    val turnStatus = parsePostgresTurnStatus(getString(23), TurnClock(rawTurnClock), AgentId(rawAgentId))
    val turnOpen = turnStatus != TurnStatus.Parked
    val cancellingHandoffPending = getBoolean(24)
    if (wasNull()) return null

    if (headCommitIndex > 0L && activityAt == null) return null
    val sessionType = AgentSessionType.entries.firstOrNull { it.wireName == rawSessionType } ?: return null
    if (sessionType != AgentSessionType.Subagent || archivedAt != null) return null

    val identity = AgentIdentity(
        tenantId = TenantId(rawTenantId),
        ownerUserId = UserId(rawOwnerUserId),
        agentId = AgentId(rawAgentId),
        rootAgentId = AgentId(rawRootAgentId),
        parentAgentId = AgentId(rawParentAgentId),
    )
    val runnerKind = when (PostgresRunnerKind.fromWireName(rawRunnerKind)) {
        PostgresRunnerKind.Responses -> SessionRunnerKind.Responses
        PostgresRunnerKind.Gemini -> SessionRunnerKind.Gemini
        PostgresRunnerKind.Acp -> SessionRunnerKind.Acp
    }
    val committedTurnClock = TurnClock(rawTurnClock)
    val durable = DurableAgentState(
        identity = identity,
        durableVersion = durableVersion,
        head = TimelineHead(revertClock = RevertClock(rawRevertClock), headIndex = headCommitIndex),
        durablePhase = DurablePhase.fromWireName(rawDurablePhase),
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = AgentCwd(environmentId = rawCwdEnvironment, path = rawCwdPath),
        runnerRef = RunnerRef(kind = runnerKind, clientConfigId = acpClientConfigId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = null,
        childCount = childCount,
    )
    ManagerScopedAgentSnapshot(
        read = AgentRead(
            durable = durable,
            committedTurnClock = committedTurnClock,
        ),
        committedTurn = CommittedPgTurn(
            turnClock = committedTurnClock,
            turnOpen = turnOpen,
            cancellingHandoffPending = cancellingHandoffPending,
        ),
    )
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: NoSuchElementException) {
    null
}

private fun isConsistentSessionType(
    identity: AgentIdentity,
    sessionType: AgentSessionType,
    archivedAt: Instant?,
): Boolean = if (identity.isRoot) {
    when (sessionType) {
        AgentSessionType.Subagent -> false
        AgentSessionType.Archived -> archivedAt != null
        AgentSessionType.Active, AgentSessionType.Scheduled -> archivedAt == null
    }
} else {
    sessionType == AgentSessionType.Subagent && archivedAt == null
}

private fun parseManagerTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun validateManagerPageLimit(field: String, limit: Int) {
    require(limit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        "$field must be in ${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $limit."
    }
}

private fun validateManagerHistoryBounds(
    segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey?,
    limit: Int,
) {
    validateManagerPageLimit("historyLimit", limit)
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null) {
        require(afterKeyExclusive > startExclusive) {
            "afterKeyExclusive ($afterKeyExclusive) must be strictly after segmentStartExclusive ($startExclusive)."
        }
    }
}

private fun validateStrictlyAscendingAgentIds(
    agentIds: List<AgentId>,
    afterAgentIdExclusive: AgentId?,
) {
    for (index in agentIds.indices) {
        val id = agentIds[index]
        if (afterAgentIdExclusive != null) {
            require(id > afterAgentIdExclusive) {
                "AgentId ($id) must be strictly after cursor ($afterAgentIdExclusive)."
            }
        }
        if (index > 0) {
            require(agentIds[index - 1] < id) {
                "AgentIds must be strictly ascending: ${agentIds[index - 1]} vs $id."
            }
        }
    }
}

private fun managerActivityKeysetPredicateSql(
    afterExclusive: DurableSortKey.ActivityAtDescAgentKey?,
): String = when {
    afterExclusive == null -> ""
    afterExclusive.activityAt == null ->
        "\n  AND a.activity_at IS NULL\n  AND a.agent_id < ?"
    else ->
        "\n  AND (a.activity_at IS NULL OR a.activity_at < ? OR (a.activity_at = ? AND a.agent_id < ?))"
}

private fun PreparedStatement.bindManagerActivityKeyset(
    startParam: Int,
    afterExclusive: DurableSortKey.ActivityAtDescAgentKey?,
): Int {
    if (afterExclusive == null) return startParam
    val activityAt = afterExclusive.activityAt
    return if (activityAt == null) {
        setInt(startParam, afterExclusive.agentId.value)
        startParam + 1
    } else {
        val utc = activityAt.toManagerUtcOffsetDateTime()
        setObject(startParam, utc)
        setObject(startParam + 1, utc)
        setInt(startParam + 2, afterExclusive.agentId.value)
        startParam + 3
    }
}

private fun ResultSet.readManagerNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private fun Instant.toManagerUtcOffsetDateTime(): OffsetDateTime =
    OffsetDateTime.ofInstant(
        JavaInstant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong()),
        ZoneOffset.UTC,
    )

private const val ManagerSetRepeatableReadOnlySql: String =
    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"

private val ManagerAllKnownDurablePhasesSql: String =
    DurablePhase.entries.joinToString(separator = ", ") { "'${it.wireName}'" }

private val ManagerNonAwaitDurablePhasesSql: String =
    DurablePhase.entries
        .filter { it != DurablePhase.AwaitPending }
        .joinToString(separator = ", ") { "'${it.wireName}'" }

private const val VerifyManagerPrimaryRrRoAndParentScopeSql: String = """
    SELECT
        pg_catalog.current_setting('transaction_isolation'),
        pg_catalog.current_setting('transaction_read_only'),
        pg_catalog.pg_is_in_recovery(),
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS caller_role,
        p.tenant_id,
        p.owner_user_id,
        p.agent_id,
        p.root_agent_id,
        p.parent_agent_id,
        p.session_type,
        p.archived_at,
        p.child_count,
        pu.tenant_role AS owner_role
    FROM (SELECT 1) AS guard
    LEFT JOIN agents AS p
      ON p.agent_id = ?
     AND p.tenant_id = ?
    LEFT JOIN tenants AS pt
      ON pt.tenant_id = p.tenant_id
     AND pt.deleting_at IS NULL
    LEFT JOIN users AS pu
      ON pu.tenant_id = pt.tenant_id
     AND pu.user_id = p.owner_user_id
     AND pu.deleting_at IS NULL
"""

private val SelectManagerParentDirectChildCountsSql: String = """
    WITH parent_row AS (
        SELECT
            p.agent_id,
            p.tenant_id,
            p.owner_user_id,
            p.root_agent_id,
            p.child_count AS stored_child_count
        FROM agents AS p
        JOIN tenants AS t
          ON t.tenant_id = p.tenant_id
         AND t.deleting_at IS NULL
        JOIN users AS u
          ON u.tenant_id = p.tenant_id
         AND u.user_id = p.owner_user_id
         AND u.deleting_at IS NULL
        WHERE p.agent_id = ?
          AND p.tenant_id = ?
          AND p.owner_user_id = ?
          AND p.root_agent_id = ?
    ),
    direct_children AS (
        SELECT
            COUNT(*)::bigint AS total_child_count,
            COUNT(*) FILTER (
                WHERE c.tenant_id = pr.tenant_id
                  AND c.owner_user_id = pr.owner_user_id
                  AND c.root_agent_id = pr.root_agent_id
                  AND c.session_type = 'Subagent'
                  AND c.archived_at IS NULL
                  AND c.durable_phase IN ($ManagerAllKnownDurablePhasesSql)
            )::bigint AS valid_child_count,
            COUNT(*) FILTER (
                WHERE c.tenant_id = pr.tenant_id
                  AND c.owner_user_id = pr.owner_user_id
                  AND c.root_agent_id = pr.root_agent_id
                  AND c.session_type = 'Subagent'
                  AND c.archived_at IS NULL
                  AND c.durable_phase = '${DurablePhase.AwaitPending.wireName}'
            )::bigint AS await_child_count
        FROM parent_row AS pr
        JOIN agents AS c
          ON c.parent_agent_id = pr.agent_id
         AND c.parent_agent_id IS NOT NULL
    )
    SELECT
        pr.stored_child_count,
        dc.total_child_count,
        dc.valid_child_count,
        dc.await_child_count
    FROM parent_row AS pr
    CROSS JOIN direct_children AS dc
""".trimIndent()

private const val SelectManagerScopedDirectChildrenByIdsSql: String = """
    SELECT
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.durable_version,
        a.revert_clock,
        a.head_commit_index,
        a.durable_phase,
        a.has_pending_ask,
        a.name,
        a.cwd_environment,
        a.cwd_path,
        a.provider_config->>'type',
        CASE WHEN a.provider_config->>'type' = 'acp' THEN a.provider_config->>'clientConfigId' ELSE NULL END,
        a.created_at,
        a.updated_at,
        a.activity_at,
        a.session_type,
        a.archived_at,
        a.child_count,
        a.turn_clock,
        a.turn_status,
        a.cancelling_handoff_pending
    FROM agents AS a
    WHERE a.tenant_id = ?
      AND a.owner_user_id = ?
      AND a.root_agent_id = ?
      AND a.parent_agent_id = ?
      AND a.parent_agent_id IS NOT NULL
      AND a.session_type = 'Subagent'
      AND a.archived_at IS NULL
      AND a.agent_id = ANY(?)
    ORDER BY a.agent_id ASC
"""
