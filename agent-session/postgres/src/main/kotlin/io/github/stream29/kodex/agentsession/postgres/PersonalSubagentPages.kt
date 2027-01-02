package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryReply
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant as JavaInstant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

/**
 * Maximum bounded durable `await_pending` direct children hydrated in one personal G106 page read
 * without truncating or faking completeness (§5.6).
 *
 * Uses the existing §5.6 per-partition ID budget (`800`). If a parent exceeds this cap (or the
 * combined batch of parent + durable awaiting children + history slice exceeds
 * [ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS]), the reader fails closed with
 * [PersonalSubagentPageResult.BudgetExceeded] instead of silently truncating.
 */
public const val PersonalSubagentMaxDurableAwaitChildren: Int =
    ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION

/**
 * Validated personal-workspace G106 direct-child durable page request (§5.3, §5.4, §5.6, §6.3).
 *
 * Strictly scoped to personal [PersonalQueryKey.SubagentsHistory]:
 * - [includeHistory] controls whether non-`await_pending` direct-child history rows are queried;
 *   when `false`, no history keyset page is loaded (while durable `await_pending` direct children
 *   and authoritative [DurableSubagentParentAggregate] are still returned cleanly).
 * - When [includeHistory] is `true`, [segment], optional [afterKeyExclusive], and [historyLimit]
 *   (`1..200`, default `50`) define a strict `activity_at DESC NULLS LAST, agent_id DESC` keyset
 *   slice with zero `OFFSET`.
 * - [maxDurableAwaitChildren] (`1..800`, default `800`) bounds the durable `await_pending` set
 *   without truncation: exceeding it yields [PersonalSubagentPageResult.BudgetExceeded].
 * - Never carries Redis live `ActiveSet` IDs, child Ask filters, environment online flags, or
 *   manager cross-owner targets (manager G106 is a separate §4.5 snapshot that never borrows `H`).
 */
public data class PersonalSubagentPageRequest(
    public val parentAgentId: AgentId,
    public val includeHistory: Boolean = true,
    public val segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey> = QuerySegmentBounds.initial(),
    public val afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey? = null,
    public val historyLimit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    public val maxDurableAwaitChildren: Int = PersonalSubagentMaxDurableAwaitChildren,
) {
    /** Canonical U02 partition identity for the non-`await_pending` direct-child history slice. */
    public val historyQueryKey: PersonalQueryKey.SubagentsHistory
        get() = PersonalQueryKey.SubagentsHistory(parentAgentId = parentAgentId)

    /** Effective exclusive lower bound in `activity_at DESC NULLS LAST, agent_id DESC` order. */
    public val effectiveHistoryAfterExclusive: DurableSortKey.ActivityAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive

    init {
        validateSubagentHistoryBounds(
            includeHistory = includeHistory,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            historyLimit = historyLimit,
            maxDurableAwaitChildren = maxDurableAwaitChildren,
        )
    }
}

/**
 * Validates a personal G106 direct-child durable page request without throwing, returning `null`
 * if [historyLimit], [maxDurableAwaitChildren], or segment/cursor bounds violate §5.4 / §5.6.
 */
public fun validatePersonalSubagentPageRequestOrNull(
    parentAgentId: AgentId,
    includeHistory: Boolean = true,
    segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey> = QuerySegmentBounds.initial(),
    afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey? = null,
    historyLimit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    maxDurableAwaitChildren: Int = PersonalSubagentMaxDurableAwaitChildren,
): PersonalSubagentPageRequest? {
    if (historyLimit !in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        return null
    }
    if (maxDurableAwaitChildren !in 1..PersonalSubagentMaxDurableAwaitChildren) {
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
    return PersonalSubagentPageRequest(
        parentAgentId = parentAgentId,
        includeHistory = includeHistory,
        segment = segment,
        afterKeyExclusive = afterKeyExclusive,
        historyLimit = historyLimit,
        maxDurableAwaitChildren = maxDurableAwaitChildren,
    )
}

/**
 * Durable direct-child set awaiting events (`durable_phase = 'await_pending'`, strictly
 * independent of `has_pending_ask`), ordered by `agent_id ASC`, ready for upstream merge with
 * aligned `ActiveSet` direct children (`required = durableAwaitPending ∪ activeDirectChildren`, §6.3).
 *
 * Strictly durable (`AgentRead(D, committedTurnClock)` only): never fabricates `LiveTurnState` (`L`),
 * never queries Redis, and never substitutes for upstream live `ActiveSet` overlay merging.
 */
public data class PersonalSubagentDurableRequiredFacts(
    public val parentAgentId: AgentId,
    public val durableAwaitChildren: List<AgentRead>,
) {
    init {
        val seenIds = HashSet<AgentId>(durableAwaitChildren.size)
        for (index in durableAwaitChildren.indices) {
            val child = durableAwaitChildren[index]
            val id = child.identity.agentId
            require(child.identity.parentAgentId == parentAgentId) {
                "Durable awaiting child $id parentAgentId (${child.identity.parentAgentId}) != expected $parentAgentId."
            }
            require(child.durable.durablePhase == DurablePhase.AwaitPending) {
                "Durable awaiting child $id must have durablePhase == AwaitPending, got ${child.durable.durablePhase}."
            }
            require(seenIds.add(id)) {
                "PersonalSubagentDurableRequiredFacts contains duplicate agentId=$id."
            }
            if (index > 0) {
                val previousId = durableAwaitChildren[index - 1].identity.agentId
                require(previousId < id) {
                    "PersonalSubagentDurableRequiredFacts must be strictly ordered by agentId ASC: $previousId vs $id."
                }
            }
        }
    }

    /** Strictly ascending durable `await_pending` direct child IDs (before upstream `ActiveSet` union). */
    public val orderedAgentIds: List<AgentId>
        get() = durableAwaitChildren.map { it.identity.agentId }

    /** Exact count of durable `await_pending` direct children in this RR snapshot. */
    public val durableAwaitCount: Long
        get() = durableAwaitChildren.size.toLong()
}

/**
 * Bounded, strictly keyset-ordered durable history slice of non-`await_pending` direct children
 * (`durable_phase <> 'await_pending'`, ordered by `activity_at DESC NULLS LAST, agent_id DESC`)
 * captured in the same primary `REPEATABLE READ READ ONLY` snapshot (§5.4, §5.6, §6.3).
 *
 * Distinct from [PersonalSubagentDurableRequiredFacts]:
 * - Contains strictly durable non-`await_pending` direct children (`D + committedTurnClock`, no `L`).
 * - Upstream consumers merge `ActiveSet` direct children only in Segment 0 and deduplicate by
 *   [AgentId] without ever turning live `ActiveSet` members into durable keyset cursors (§5.4).
 * - When `includeHistory == false` was requested, [PersonalSubagentPageSnapshot.durableHistory] is `null`.
 */
public data class PersonalSubagentDurableHistorySlice(
    public val queryKey: PersonalQueryKey.SubagentsHistory,
    public val segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey>,
    public val afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey?,
    public val entries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>,
    public val children: List<AgentRead>,
    public val pageInfo: QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>,
) {
    init {
        validateSubagentHistoryBounds(
            includeHistory = true,
            segment = segment,
            afterKeyExclusive = afterKeyExclusive,
            historyLimit = pageInfo.requestedLimit,
            maxDurableAwaitChildren = PersonalSubagentMaxDurableAwaitChildren,
        )
        require(entries.size == children.size) {
            "History entries size (${entries.size}) must match children size (${children.size})."
        }
        require(entries.size <= pageInfo.requestedLimit) {
            "History entries size (${entries.size}) exceeds requestedLimit (${pageInfo.requestedLimit})."
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seenIds = HashSet<AgentId>(entries.size)
        for (index in entries.indices) {
            val entry = entries[index]
            val child = children[index]
            require(entry.id == child.identity.agentId) {
                "History entry[$index] id (${entry.id}) must match child agentId (${child.identity.agentId})."
            }
            require(child.identity.parentAgentId == queryKey.parentAgentId) {
                "History child ${child.identity.agentId} parentAgentId (${child.identity.parentAgentId}) != ${queryKey.parentAgentId}."
            }
            require(child.durable.durablePhase != DurablePhase.AwaitPending) {
                "History child ${child.identity.agentId} must not have durablePhase == AwaitPending."
            }
            val expectedSortKey = DurableSortKey.ActivityAtDescAgentKey.fromDurable(child.durable)
            require(entry.sortKey == expectedSortKey) {
                "History entry[$index] sortKey (${entry.sortKey}) must match durable sortKey ($expectedSortKey)."
            }
            require(seenIds.add(entry.id)) {
                "PersonalSubagentDurableHistorySlice contains duplicate agentId=${entry.id}."
            }
            if (effectiveAfter != null) {
                require(entry.sortKey > effectiveAfter) {
                    "History entry sortKey (${entry.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(entries[index - 1].sortKey < entry.sortKey) {
                    "History entries must be strictly ordered: ${entries[index - 1].sortKey} vs ${entry.sortKey}."
                }
            }
        }
        require(entries.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match last entry sortKey (${entries.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(entries.size == pageInfo.requestedLimit) {
                "hasMore == true requires full page (${pageInfo.requestedLimit}), got ${entries.size}."
            }
        }
    }

    /** Strictly ordered non-`await_pending` direct child IDs in this durable keyset slice. */
    public val orderedAgentIds: List<AgentId>
        get() = entries.map(QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>::id)
}

/**
 * Authoritative durable personal G106 direct-child page snapshot captured under one primary
 * `REPEATABLE READ READ ONLY` cut `Hq` (§5.2, §5.3, §5.4, §5.6, §6.3).
 *
 * Explicitly separates:
 * - [parent]: authoritative owned parent [AgentRead] (`D + committedTurnClock`, carrying
 *   `parent.durable.cwd` and `parent.durable.childCount`, zero `environmentOnline` or `L`);
 * - [durableAggregate]: authoritative same-RR [DurableSubagentParentAggregate] (`childCount`,
 *   `durableAwaitCount`) from [ChildDurableAggregates], ready for upstream live `runningCount`
 *   correction via `applySubagentParentLiveCorrection`;
 * - [durableRequired]: durable `await_pending` direct children (`agent_id ASC`, independent of
 *   `has_pending_ask`) awaiting upstream union with aligned `ActiveSet` direct children;
 * - [durableHistory]: optional strictly keyset-ordered non-`await_pending` durable history slice
 *   (`activity_at DESC NULLS LAST, agent_id DESC`), `null` iff `includeHistory == false`.
 *
 * Never embeds live `ActiveSet`, `LiveTurnState` (`L`), environment reachability, or child Ask
 * promotions into PostgreSQL predicates.
 */
public data class PersonalSubagentPageSnapshot(
    public val parent: AgentRead,
    public val durableAggregate: DurableSubagentParentAggregate,
    public val durableRequired: PersonalSubagentDurableRequiredFacts,
    public val durableHistory: PersonalSubagentDurableHistorySlice?,
) {
    init {
        val parentId = parent.identity.agentId
        require(durableRequired.parentAgentId == parentId) {
            "durableRequired.parentAgentId (${durableRequired.parentAgentId}) != parent.agentId ($parentId)."
        }
        require(parent.durable.childCount == durableAggregate.childCount) {
            "Parent durable childCount (${parent.durable.childCount}) != durableAggregate.childCount (${durableAggregate.childCount})."
        }
        require(durableRequired.durableAwaitCount == durableAggregate.durableAwaitCount) {
            "durableRequired count (${durableRequired.durableAwaitCount}) != durableAggregate.durableAwaitCount (${durableAggregate.durableAwaitCount})."
        }
        val requiredIds = durableRequired.orderedAgentIds.toHashSet()
        if (durableHistory != null) {
            require(durableHistory.queryKey.parentAgentId == parentId) {
                "durableHistory.parentAgentId (${durableHistory.queryKey.parentAgentId}) != parent.agentId ($parentId)."
            }
            for (child in durableHistory.children) {
                require(child.identity.agentId !in requiredIds) {
                    "Direct child ${child.identity.agentId} cannot appear in both durableRequired and durableHistory."
                }
            }
        }
    }

    /** Authoritative parent [AgentId]. */
    public val parentAgentId: AgentId
        get() = parent.identity.agentId

    /** Authoritative total non-`await_pending` durable direct children (`childCount - durableAwaitCount`). */
    public val durableHistoryTotalCount: Long
        get() = durableAggregate.childCount - durableAggregate.durableAwaitCount

    /**
     * All hydrated direct children in this snapshot indexed by [AgentId] (`durableRequired` union
     * `durableHistory`, strictly disjoint), carrying `D + committedTurnClock` only (no `L`).
     */
    public val hydratedChildrenById: Map<AgentId, AgentRead>
        get() = buildMap(durableRequired.durableAwaitChildren.size + (durableHistory?.children?.size ?: 0)) {
            for (child in durableRequired.durableAwaitChildren) {
                put(child.identity.agentId, child)
            }
            if (durableHistory != null) {
                for (child in durableHistory.children) {
                    put(child.identity.agentId, child)
                }
            }
        }

    /** Wraps this durable page snapshot and its aligned cut `Hq` into the canonical §5.3 [QueryReply]. */
    public fun toQueryReply(
        cut: AgentWatermark,
    ): QueryReply<PersonalSubagentPageSnapshot, QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>?> =
        QueryReply(
            snapshot = this,
            cut = cut,
            pageInfo = durableHistory?.pageInfo,
        )
}

/** Converts a ready [PersonalSubagentPageSnapshot] into its canonical §5.3 [QueryReply]. */
public fun PersonalQuerySnapshotResult.Ready<PersonalSubagentPageResult.Ready>.toQueryReply():
    QueryReply<PersonalSubagentPageSnapshot, QueryPageInfo<DurableSortKey.ActivityAtDescAgentKey>?> =
    value.page.toQueryReply(cut)

/** Deterministic budget-overflow dimension for [PersonalSubagentPageResult.BudgetExceeded] (§5.6). */
public enum class PersonalSubagentPageBudgetKind {
    /** Durable `await_pending` direct children exceeded [PersonalSubagentPageRequest.maxDurableAwaitChildren]. */
    DurableAwaitChildrenExceeded,

    /** Combined unique agent batch (`parent + durableAwaitChildren + historySlice`) exceeded `MAX_WORKSPACE_CATALOG_AGENTS`. */
    WorkspaceHydrationBatchExceeded,
}

/**
 * Domain outcome returned inside [PersonalQuerySnapshotResult.Ready] by [PersonalSubagentPageReader]
 * so missing/invisible parents and budget overflows are never confused with empty pages or corruption.
 */
public sealed interface PersonalSubagentPageResult {
    /** Authorized owned parent and complete durable subagent page captured inside one primary RR RO cut. */
    public data class Ready(
        public val page: PersonalSubagentPageSnapshot,
    ) : PersonalSubagentPageResult

    /**
     * Requested [parentAgentId] does not exist or is not owned by the personal caller's
     * `(tenantId, ownerUserId)` in this RR snapshot (never leaks cross-owner existence or manager rows).
     */
    public data class ParentNotFoundOrNotOwned(
        public val parentAgentId: AgentId,
    ) : PersonalSubagentPageResult

    /**
     * Explicit fail-closed budget rejection without silently truncating [durableRequired] or
     * pretending the page is complete (§5.6).
     */
    public data class BudgetExceeded(
        public val parentAgentId: AgentId,
        public val budgetKind: PersonalSubagentPageBudgetKind,
        public val observedCount: Long,
        public val maxAllowed: Int,
        public val durableAggregate: DurableSubagentParentAggregate,
    ) : PersonalSubagentPageResult {
        init {
            require(maxAllowed > 0) { "BudgetExceeded.maxAllowed must be positive, got $maxAllowed." }
            require(observedCount > maxAllowed.toLong()) {
                "BudgetExceeded.observedCount ($observedCount) must exceed maxAllowed ($maxAllowed)."
            }
        }
    }
}

/**
 * Same-connection personal G106 direct-child durable page reader composable with
 * [PersonalQuerySnapshot.execute] via [PersonalQueryReader] and [PersonalQueryContext]
 * (§2.6, §3.3, §5.2–§5.6, §6.3).
 *
 * Invariants:
 * - Strictly personal-workspace scoped (`AgentAction.Personal` + `AgentAction.ListAgents` +
 *   `AgentAction.History` self-only ownership on `(tenant_id, owner_user_id)`): never crosses owners,
 *   never serves manager G106,
 *   never borrows personal `H_agent` for managers, and never returns success for unauthorized,
 *   missing, budget-exceeded, or corrupted data.
 * - Executes strictly on [PersonalQueryContext.connection] inside the caller's single primary
 *   `REPEATABLE READ READ ONLY` transaction: never opens/commits/rolls back transactions, never
 *   opens secondary connections, never writes or locks rows, never touches `h_resource`, and never
 *   reads Redis or legacy `subagent_directory` / `catalog_frontier`.
 * - Hits M4 partial indexes `idx_agents_subagent_await` (`durable_phase = 'await_pending'`,
 *   independent of `has_pending_ask`, ordered `agent_id ASC`) and `idx_agents_subagent_history`
 *   (`durable_phase <> 'await_pending'`, ordered `activity_at DESC NULLS LAST, agent_id DESC` with
 *   strict keyset pagination via `LIMIT + 1` and zero `OFFSET`).
 * - Reuses [ChildDurableAggregates.readChildAggregatesForParents] and [PersonalQueryContext.readOwnedAgents]
 *   in the exact same RR snapshot for authoritative `(childCount, durableAwaitCount)` and batched
 *   `AgentRead(D, committedTurnClock)` hydration.
 */
public object PersonalSubagentPageReader {
    /**
     * Builds a composable [PersonalQueryReader] for one personal G106 direct-child durable page
     * to be executed inside [PersonalQuerySnapshot.execute].
     */
    public fun reader(
        request: PersonalSubagentPageRequest,
    ): PersonalQueryReader<PersonalSubagentPageResult> = PersonalQueryReader { context ->
        readInContext(context = context, request = request)
    }

    /**
     * Executes one personal G106 direct-child durable page read inside an already-verified
     * [PersonalQueryContext] (same primary `REPEATABLE READ READ ONLY` connection and cut `Hq`).
     */
    public fun readInContext(
        context: PersonalQueryContext,
        request: PersonalSubagentPageRequest,
    ): PersonalQueryReadOutcome<PersonalSubagentPageResult> {
        if (!isPersonalSubagentCallerAuthorized(context.caller, context.owner)) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }
        val parentId = request.parentAgentId
        val aggregateResult = ChildDurableAggregates.readChildAggregatesForParents(
            connection = context.connection,
            owner = context.owner,
            parentAgentIds = setOf(parentId),
        )
        val durableAggregate = when (aggregateResult) {
            is PersonalDurableAggregateReadResult.ResyncRequired ->
                return PersonalQueryReadOutcome.Corrupted(aggregateResult.reason)
            is PersonalDurableAggregateReadResult.Ready -> when (
                val replacement = aggregateResult.replacements.byParentAgentId[parentId]
            ) {
                null -> return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                ChildDurableParentReplacement.ParentRemoved ->
                    return PersonalQueryReadOutcome.Ready(
                        PersonalSubagentPageResult.ParentNotFoundOrNotOwned(parentId),
                    )
                is ChildDurableParentReplacement.Present -> replacement.aggregate
            }
        }

        if (durableAggregate.durableAwaitCount > request.maxDurableAwaitChildren.toLong()) {
            return PersonalQueryReadOutcome.Ready(
                PersonalSubagentPageResult.BudgetExceeded(
                    parentAgentId = parentId,
                    budgetKind = PersonalSubagentPageBudgetKind.DurableAwaitChildrenExceeded,
                    observedCount = durableAggregate.durableAwaitCount,
                    maxAllowed = request.maxDurableAwaitChildren,
                    durableAggregate = durableAggregate,
                ),
            )
        }

        val awaitIds = readDurableAwaitChildIdsOrNull(
            connection = context.connection,
            owner = context.owner,
            parentAgentId = parentId,
            maxAllowed = request.maxDurableAwaitChildren,
        ) ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)

        if (awaitIds.size > request.maxDurableAwaitChildren ||
            awaitIds.size.toLong() != durableAggregate.durableAwaitCount
        ) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val historyKeyset = if (request.includeHistory) {
            readHistoryKeysetEntriesOrNull(
                connection = context.connection,
                owner = context.owner,
                request = request,
            ) ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        } else {
            null
        }

        val requiredSet = LinkedHashSet<AgentId>(awaitIds.size)
        for (childId in awaitIds) {
            if (childId == parentId || !requiredSet.add(childId)) {
                return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            }
        }

        val historyEntries: List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>?
        val historyHasMore: Boolean
        if (historyKeyset != null) {
            historyHasMore = historyKeyset.size > request.historyLimit
            historyEntries = if (historyHasMore) {
                historyKeyset.subList(0, request.historyLimit).toList()
            } else {
                historyKeyset
            }
            val seenHistory = HashSet<AgentId>(historyEntries.size)
            for (entry in historyEntries) {
                if (entry.id == parentId || entry.id in requiredSet || !seenHistory.add(entry.id)) {
                    return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                }
            }
            val durableNonAwaitCount = durableAggregate.childCount - durableAggregate.durableAwaitCount
            if (request.effectiveHistoryAfterExclusive == null && !historyHasMore) {
                if (historyEntries.size.toLong() != durableNonAwaitCount) {
                    return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                }
            } else if (historyHasMore) {
                if (historyEntries.size != request.historyLimit || historyEntries.size.toLong() >= durableNonAwaitCount) {
                    return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                }
            } else if (historyEntries.size.toLong() > durableNonAwaitCount) {
                return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            }
        } else {
            historyHasMore = false
            historyEntries = null
        }

        val batchIds = LinkedHashSet<AgentId>(1 + awaitIds.size + (historyEntries?.size ?: 0))
        batchIds.add(parentId)
        batchIds.addAll(awaitIds)
        if (historyEntries != null) {
            for (entry in historyEntries) {
                batchIds.add(entry.id)
            }
        }
        if (batchIds.size > ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS) {
            return PersonalQueryReadOutcome.Ready(
                PersonalSubagentPageResult.BudgetExceeded(
                    parentAgentId = parentId,
                    budgetKind = PersonalSubagentPageBudgetKind.WorkspaceHydrationBatchExceeded,
                    observedCount = batchIds.size.toLong(),
                    maxAllowed = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
                    durableAggregate = durableAggregate,
                ),
            )
        }

        val hydrated = when (val batchOutcome = context.readOwnedAgents(batchIds)) {
            is PersonalQueryReadOutcome.Corrupted -> return batchOutcome
            is PersonalQueryReadOutcome.Ready -> batchOutcome.value
        }
        if (hydrated.size != batchIds.size) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val parentRead = hydrated[parentId]
            ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        if (parentRead.identity.tenantId != context.owner.tenantId ||
            parentRead.identity.ownerUserId != context.owner.ownerUserId ||
            parentRead.durable.childCount != durableAggregate.childCount
        ) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }

        val expectedChildRootId = parentRead.identity.rootAgentId
        val awaitChildren = ArrayList<AgentRead>(awaitIds.size)
        for (childId in awaitIds) {
            val childRead = hydrated[childId]
                ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            if (childRead.identity.tenantId != context.owner.tenantId ||
                childRead.identity.ownerUserId != context.owner.ownerUserId ||
                childRead.identity.parentAgentId != parentId ||
                childRead.identity.rootAgentId != expectedChildRootId ||
                childRead.durable.durablePhase != DurablePhase.AwaitPending
            ) {
                return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            }
            awaitChildren.add(childRead)
        }

        val durableHistorySlice = if (historyEntries != null) {
            val historyChildren = ArrayList<AgentRead>(historyEntries.size)
            for (entry in historyEntries) {
                val childRead = hydrated[entry.id]
                    ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                if (childRead.identity.tenantId != context.owner.tenantId ||
                    childRead.identity.ownerUserId != context.owner.ownerUserId ||
                    childRead.identity.parentAgentId != parentId ||
                    childRead.identity.rootAgentId != expectedChildRootId ||
                    childRead.durable.durablePhase == DurablePhase.AwaitPending ||
                    DurableSortKey.ActivityAtDescAgentKey.fromDurable(childRead.durable) != entry.sortKey
                ) {
                    return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
                }
                historyChildren.add(childRead)
            }
            val pageInfo = QueryPageInfo(
                hasMore = historyHasMore,
                tailKeyInclusive = historyEntries.lastOrNull()?.sortKey,
                requestedLimit = request.historyLimit,
            )
            PersonalSubagentDurableHistorySlice(
                queryKey = request.historyQueryKey,
                segment = request.segment,
                afterKeyExclusive = request.afterKeyExclusive,
                entries = historyEntries,
                children = historyChildren,
                pageInfo = pageInfo,
            )
        } else {
            null
        }

        val page = PersonalSubagentPageSnapshot(
            parent = parentRead,
            durableAggregate = durableAggregate,
            durableRequired = PersonalSubagentDurableRequiredFacts(
                parentAgentId = parentId,
                durableAwaitChildren = awaitChildren,
            ),
            durableHistory = durableHistorySlice,
        )
        return PersonalQueryReadOutcome.Ready(PersonalSubagentPageResult.Ready(page = page))
    }

    /**
     * Executes one personal G106 direct-child durable page read on the caller's already-open
     * primary `REPEATABLE READ READ ONLY` [connection], aligned to personal cut `Hq` and optional
     * [minWatermark] (`H_start`) via [PersonalQuerySnapshot.execute] (§5.3).
     */
    public fun readSubagentPage(
        connection: Connection,
        caller: UserContext,
        request: PersonalSubagentPageRequest,
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalSubagentPageResult> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isPersonalSubagentCallerAuthorized(caller, owner)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        return PersonalQuerySnapshot.execute(
            connection = connection,
            caller = caller,
            minWatermark = minWatermark,
            reader = reader(request),
        )
    }

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] and executes one
     * personal G106 direct-child durable page read aligned to personal cut `Hq` and optional
     * [minWatermark] (`H_start`) via [PersonalQuerySnapshot.execute] (§5.3).
     */
    public suspend fun readSubagentPage(
        database: PostgresDatabase,
        caller: UserContext,
        request: PersonalSubagentPageRequest,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalSubagentPageResult> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isPersonalSubagentCallerAuthorized(caller, owner)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        return PersonalQuerySnapshot.execute(
            database = database,
            caller = caller,
            minWatermark = minWatermark,
            dispatcher = dispatcher,
            reader = reader(request),
        )
    }
}

private fun isPersonalSubagentCallerAuthorized(
    caller: UserContext,
    owner: ProjectionOwner,
): Boolean {
    if (caller.tenantId != owner.tenantId || caller.userId != owner.ownerUserId) {
        return false
    }
    if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Personal)) {
        return false
    }
    val listScope = reviewAgentAccess(caller, AgentAction.ListAgents)
    if (listScope == AgentScope.None || !caller.canAccessAgent(caller, AgentAction.ListAgents)) {
        return false
    }
    val historyScope = reviewAgentAccess(caller, AgentAction.History)
    if (historyScope == AgentScope.None || !caller.canAccessAgent(caller, AgentAction.History)) {
        return false
    }
    val bound = currentUserOrNull() ?: return true
    val original = originalAgentCaller()
    if (bound != caller || original != caller) {
        return false
    }
    return original.canAccessAgent(caller, AgentAction.Personal) &&
        original.canAccessAgent(caller, AgentAction.ListAgents) &&
        original.canAccessAgent(caller, AgentAction.History)
}

private fun validateSubagentHistoryBounds(
    includeHistory: Boolean,
    segment: QuerySegmentBounds<DurableSortKey.ActivityAtDescAgentKey>,
    afterKeyExclusive: DurableSortKey.ActivityAtDescAgentKey?,
    historyLimit: Int,
    maxDurableAwaitChildren: Int,
) {
    require(historyLimit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
        "PersonalSubagentPage historyLimit must be in " +
            "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got $historyLimit."
    }
    require(maxDurableAwaitChildren in 1..PersonalSubagentMaxDurableAwaitChildren) {
        "PersonalSubagentPage maxDurableAwaitChildren must be in 1..$PersonalSubagentMaxDurableAwaitChildren, " +
            "got $maxDurableAwaitChildren."
    }
    if (!includeHistory) {
        require(segment.segmentIndex == 0 && segment.segmentStartExclusive == null && afterKeyExclusive == null) {
            "PersonalSubagentPage with includeHistory=false must not specify a history segment or cursor."
        }
        return
    }
    val startExclusive = segment.segmentStartExclusive
    if (startExclusive != null && afterKeyExclusive != null) {
        require(afterKeyExclusive > startExclusive) {
            "PersonalSubagentPage afterKeyExclusive ($afterKeyExclusive) must be strictly after " +
                "segmentStartExclusive ($startExclusive)."
        }
    }
}

private fun readDurableAwaitChildIdsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    parentAgentId: AgentId,
    maxAllowed: Int,
): List<AgentId>? {
    val fetched = ArrayList<AgentId>(minOf(maxAllowed, 64))
    var previousId: AgentId? = null
    connection.prepareStatement(SelectDirectAwaitPendingChildIdsSql).use { stmt ->
        stmt.setInt(1, parentAgentId.value)
        stmt.setString(2, owner.tenantId.value)
        stmt.setString(3, owner.ownerUserId.value)
        stmt.setInt(4, maxAllowed + 1)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (fetched.size > maxAllowed) {
                    return null
                }
                val rawId = rows.getInt(1)
                if (rows.wasNull() || rawId < 0) {
                    return null
                }
                val id = AgentId(rawId)
                val priorId = previousId
                if (priorId != null && priorId >= id) {
                    return null
                }
                previousId = id
                fetched.add(id)
            }
        }
    }
    return fetched
}

private fun readHistoryKeysetEntriesOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    request: PersonalSubagentPageRequest,
): List<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>? {
    val effectiveAfter = request.effectiveHistoryAfterExclusive
    val keysetClause = activityAtKeysetPredicateSql(effectiveAfter)
    val sql = """
        SELECT a.agent_id, a.activity_at
        FROM agents AS a
        WHERE a.parent_agent_id IS NOT NULL
          AND a.parent_agent_id = ?
          AND a.durable_phase <> '${DurablePhase.AwaitPending.wireName}'
          AND a.tenant_id = ?
          AND a.owner_user_id = ?$keysetClause
        ORDER BY a.activity_at DESC NULLS LAST, a.agent_id DESC
        LIMIT ?
    """.trimIndent()
    val fetched = ArrayList<QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>>(request.historyLimit + 1)
    var previousKey: DurableSortKey.ActivityAtDescAgentKey? = null
    connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setInt(param++, request.parentAgentId.value)
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param++, owner.ownerUserId.value)
        param = stmt.bindActivityAtKeyset(param, effectiveAfter)
        stmt.setInt(param, request.historyLimit + 1)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                if (fetched.size > request.historyLimit) {
                    return null
                }
                val entry = rows.readSubagentHistoryEntryOrNull() ?: return null
                if (effectiveAfter != null && entry.sortKey <= effectiveAfter) {
                    return null
                }
                val priorKey = previousKey
                if (priorKey != null && priorKey >= entry.sortKey) {
                    return null
                }
                previousKey = entry.sortKey
                fetched.add(entry)
            }
        }
    }
    return fetched
}

private fun activityAtKeysetPredicateSql(
    afterExclusive: DurableSortKey.ActivityAtDescAgentKey?,
): String = when {
    afterExclusive == null -> ""
    afterExclusive.activityAt == null ->
        "\n  AND a.activity_at IS NULL\n  AND a.agent_id < ?"
    else ->
        "\n  AND (a.activity_at IS NULL OR a.activity_at < ? OR (a.activity_at = ? AND a.agent_id < ?))"
}

private fun PreparedStatement.bindActivityAtKeyset(
    startParam: Int,
    afterExclusive: DurableSortKey.ActivityAtDescAgentKey?,
): Int {
    if (afterExclusive == null) return startParam
    val activityAt = afterExclusive.activityAt
    return if (activityAt == null) {
        setInt(startParam, afterExclusive.agentId.value)
        startParam + 1
    } else {
        val utc = activityAt.toUtcOffsetDateTime()
        setObject(startParam, utc)
        setObject(startParam + 1, utc)
        setInt(startParam + 2, afterExclusive.agentId.value)
        startParam + 3
    }
}

private fun ResultSet.readSubagentHistoryEntryOrNull(): QueryPrefixEntry<AgentId, DurableSortKey.ActivityAtDescAgentKey>? {
    val rawAgentId = getInt(1)
    if (wasNull() || rawAgentId < 0) return null
    val agentId = AgentId(rawAgentId)
    val activityAt = readNullableInstant(2)
    val sortKey = DurableSortKey.ActivityAtDescAgentKey(
        activityAt = activityAt,
        agentId = agentId,
    )
    return QueryPrefixEntry(id = agentId, sortKey = sortKey)
}

private fun ResultSet.readNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private fun Instant.toUtcOffsetDateTime(): OffsetDateTime =
    OffsetDateTime.ofInstant(
        JavaInstant.ofEpochSecond(epochSeconds, nanosecondsOfSecond.toLong()),
        ZoneOffset.UTC,
    )

private val SelectDirectAwaitPendingChildIdsSql: String = """
    SELECT a.agent_id
    FROM agents AS a
    WHERE a.parent_agent_id IS NOT NULL
      AND a.parent_agent_id = ?
      AND a.durable_phase = '${DurablePhase.AwaitPending.wireName}'
      AND a.tenant_id = ?
      AND a.owner_user_id = ?
    ORDER BY a.agent_id ASC
    LIMIT ?
""".trimIndent()
