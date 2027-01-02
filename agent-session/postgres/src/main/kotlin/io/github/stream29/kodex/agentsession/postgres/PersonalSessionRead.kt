package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableEnvironmentSessionAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSessionGroupAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryReply
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/**
 * Validated G120 personal-workspace same-RR Sessions read request joining an optional folded
 * group-heads page ([groupHeads]) with up to `16` expanded group pages ([expandedGroups], total
 * requested agents `<= 200`) under one canonical [PersonalQueryKey.SessionGroups] scope
 * (§3.3, §4.5, §5.2–§5.6, §6.3, U13).
 *
 * Invariants:
 * - Must request [groupHeads], at least one expanded group page, or both.
 * - Every expanded group page retains its own independent [QuerySegmentBounds], [afterKeyExclusive]
 *   anchor, and `limit`, while matching [queryKey.filter] (and [queryKey.environmentId] when set).
 * - Expanded groups need not appear inside the returned [groupHeads] page (e.g. groups pinned from
 *   earlier/later segments or when `groupHeads == null`); their authoritative durable headers and
 *   environment parent aggregates are still batch-loaded via [RootDurableAggregates] in the exact
 *   same RR snapshot without fabricating headers from root `D`.
 * - Strictly rejects `> 16` expanded groups, total requested expanded agents `> 200`, duplicate
 *   group keys, cross-filter/cross-environment mixes, `OFFSET`, and cross-owner scopes.
 */
public data class PersonalSessionReadRequest(
    public val queryKey: PersonalQueryKey.SessionGroups = PersonalQueryKey.SessionGroups(),
    public val groupHeads: PersonalSessionGroupHeadsRequest? = PersonalSessionGroupHeadsRequest(queryKey = queryKey),
    public val expandedGroups: PersonalSessionGroupBatchRequest = PersonalSessionGroupBatchRequest(emptyList()),
) {
    init {
        validateSessionReadRequest(
            queryKey = queryKey,
            groupHeads = groupHeads,
            expandedGroups = expandedGroups,
        )
    }

    /** Whether this G120 request includes a folded group-heads page slice. */
    public val includesGroupHeads: Boolean
        get() = groupHeads != null

    /** Ordered distinct `(environmentId, cwdPath)` identities of requested expanded groups. */
    public val expandedCwds: List<AgentCwd>
        get() = expandedGroups.requests.map { it.queryKey.cwd }

    /** Sum of requested page limits across all [expandedGroups] (`0..200`). */
    public val totalRequestedExpandedAgents: Int
        get() = expandedGroups.totalRequestedLimit

    public companion object {
        /** Builds a folded group-heads-only G120 request (zero expanded groups). */
        public fun groupHeadsOnly(
            groupHeads: PersonalSessionGroupHeadsRequest = PersonalSessionGroupHeadsRequest(),
        ): PersonalSessionReadRequest = PersonalSessionReadRequest(
            queryKey = groupHeads.queryKey,
            groupHeads = groupHeads,
            expandedGroups = PersonalSessionGroupBatchRequest(emptyList()),
        )

        /** Builds an expanded-groups-only G120 request (`groupHeads == null`, `1..16` groups, total limit `<= 200`). */
        public fun expandedGroupsOnly(
            queryKey: PersonalQueryKey.SessionGroups,
            expandedGroups: PersonalSessionGroupBatchRequest,
        ): PersonalSessionReadRequest = PersonalSessionReadRequest(
            queryKey = queryKey,
            groupHeads = null,
            expandedGroups = expandedGroups,
        )

        /** Convenience factory building an expanded-groups-only G120 request from explicit page requests. */
        public fun expandedGroupsOnly(
            queryKey: PersonalQueryKey.SessionGroups,
            expandedRequests: List<PersonalSessionGroupPageRequest>,
        ): PersonalSessionReadRequest = expandedGroupsOnly(
            queryKey = queryKey,
            expandedGroups = PersonalSessionGroupBatchRequest(expandedRequests),
        )
    }
}

/**
 * Validates a G120 personal Sessions read request without throwing, returning `null` if neither
 * group heads nor expanded groups are requested, if `groupHeads.queryKey != queryKey`, or if any
 * expanded group violates `<= 16` groups, `<= 200` total agents, distinct keys, [queryKey.filter],
 * or [queryKey.environmentId] (§5.4, §5.6).
 */
public fun validatePersonalSessionReadRequestOrNull(
    queryKey: PersonalQueryKey.SessionGroups = PersonalQueryKey.SessionGroups(),
    groupHeads: PersonalSessionGroupHeadsRequest? = PersonalSessionGroupHeadsRequest(queryKey = queryKey),
    expandedGroups: PersonalSessionGroupBatchRequest = PersonalSessionGroupBatchRequest(emptyList()),
): PersonalSessionReadRequest? {
    if (!isSessionReadRequestValid(queryKey, groupHeads, expandedGroups.requests)) {
        return null
    }
    return PersonalSessionReadRequest(
        queryKey = queryKey,
        groupHeads = groupHeads,
        expandedGroups = expandedGroups,
    )
}

/**
 * Non-throwing overload validating raw [expandedRequests] (checking `<= 16` groups, `<= 200` total
 * limit, duplicate group keys, filter/environment consistency) before constructing
 * [PersonalSessionReadRequest].
 */
public fun validatePersonalSessionReadRequestOrNull(
    queryKey: PersonalQueryKey.SessionGroups,
    expandedRequests: List<PersonalSessionGroupPageRequest>,
    groupHeads: PersonalSessionGroupHeadsRequest? = null,
): PersonalSessionReadRequest? {
    if (!isSessionReadRequestValid(queryKey, groupHeads, expandedRequests)) {
        return null
    }
    return PersonalSessionReadRequest(
        queryKey = queryKey,
        groupHeads = groupHeads,
        expandedGroups = PersonalSessionGroupBatchRequest(expandedRequests.toList()),
    )
}

/**
 * One strictly ordered durable root item inside an expanded G120 personal Sessions group page
 * (§5.3, §5.4, §6.3).
 *
 * Pairs same-RR authoritative `D + committedTurnClock` ([AgentRead], never fabricated `L`) with its
 * frozen keyset [sortKey] (`updatedAt DESC NULLS LAST, agentId DESC`).
 */
public data class PersonalSessionGroupPageItem(
    public val read: AgentRead,
    public val sortKey: DurableSortKey.UpdatedAtDescAgentKey,
) {
    init {
        require(read.identity.isRoot && read.identity.agentId == read.identity.rootAgentId) {
            "PersonalSessionGroupPageItem requires a self-rooted root AgentRead, got ${read.identity}."
        }
        require(sortKey.agentId == read.identity.agentId && sortKey.updatedAt == read.durable.updatedAt) {
            "PersonalSessionGroupPageItem sortKey ($sortKey) must match AgentRead (${read.identity.agentId}, ${read.durable.updatedAt})."
        }
    }

    public val agentId: AgentId
        get() = read.identity.agentId

    public val durable: DurableAgentState
        get() = read.durable

    public val committedTurnClock: TurnClock
        get() = read.committedTurnClock

    /** Contiguous prefix entry matching `PersonalQueryCoverage` over `(AgentId, UpdatedAtDescAgentKey)`. */
    public val prefixEntry: QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>
        get() = QueryPrefixEntry(id = agentId, sortKey = sortKey)
}

/**
 * One expanded G120 personal Sessions `(environmentId, cwdPath)` group page joined with its
 * authoritative durable group header and complete per-lifecycle aggregates in the exact same primary
 * `REPEATABLE READ READ ONLY` snapshot `Hq` (§5.2–§5.6, §6.3).
 *
 * - [durableAggregate] and [aggregatesByLifecycle] ALWAYS reflect the authoritative full-group
 *   durable state at `Hq` (never inferred from `items.size`).
 * - [durableHead] is non-null iff `durableAggregate.total > 0L` (even when [inGroupHeadsPage] is
 *   `false`, i.e. when the expanded group falls outside the current group-heads page or no group
 *   heads page was requested), and `null` iff the group currently has `0` matching roots under
 *   [queryKey.filter] (in which case [durableAggregate] is [DurableSessionGroupAggregate.Zero],
 *   [items] is empty, and `pageInfo.hasMore` is `false`).
 * - Retains this group's independent [segment], [afterKeyExclusive] anchor, and [pageInfo].
 */
public data class PersonalExpandedSessionGroupPage(
    public val queryKey: PersonalQueryKey.SessionGroupPage,
    public val segment: QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>,
    public val afterKeyExclusive: DurableSortKey.UpdatedAtDescAgentKey?,
    public val items: List<PersonalSessionGroupPageItem>,
    public val pageInfo: QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>,
    public val durableHead: PersonalSessionGroupHead?,
    public val durableAggregate: DurableSessionGroupAggregate,
    public val aggregatesByLifecycle: Map<SessionLifecycleKind, DurableSessionGroupAggregate>,
    public val inGroupHeadsPage: Boolean,
) {
    init {
        require(pageInfo.requestedLimit in ProjectionCoverageBudgets.MIN_PAGE_SIZE..ProjectionCoverageBudgets.MAX_PAGE_SIZE) {
            "PersonalExpandedSessionGroupPage requestedLimit must be in " +
                "${ProjectionCoverageBudgets.MIN_PAGE_SIZE}..${ProjectionCoverageBudgets.MAX_PAGE_SIZE}, got ${pageInfo.requestedLimit}."
        }
        val startExclusive = segment.segmentStartExclusive
        if (startExclusive != null && afterKeyExclusive != null) {
            require(afterKeyExclusive > startExclusive) {
                "Expanded group ${queryKey.cwd} afterKeyExclusive ($afterKeyExclusive) must be strictly after " +
                    "segmentStartExclusive ($startExclusive)."
            }
        }
        require(items.size <= pageInfo.requestedLimit) {
            "Expanded group ${queryKey.cwd} items (${items.size}) exceed requestedLimit (${pageInfo.requestedLimit})."
        }
        require(items.lastOrNull()?.sortKey == pageInfo.tailKeyInclusive) {
            "Expanded group ${queryKey.cwd} pageInfo.tailKeyInclusive (${pageInfo.tailKeyInclusive}) must match " +
                "last item sortKey (${items.lastOrNull()?.sortKey})."
        }
        if (pageInfo.hasMore) {
            require(items.size == pageInfo.requestedLimit) {
                "Expanded group ${queryKey.cwd} hasMore == true requires full page (${pageInfo.requestedLimit}), got ${items.size}."
            }
        }
        val expectedLifecycles = sessionReadLifecyclesForFilter(queryKey.filter)
        require(aggregatesByLifecycle.keys == expectedLifecycles) {
            "Expanded group ${queryKey.cwd} aggregatesByLifecycle keys (${aggregatesByLifecycle.keys}) must equal $expectedLifecycles."
        }
        val folded = foldSessionReadLifecycleAggregatesOrNull(aggregatesByLifecycle.values)
        require(folded != null && folded == durableAggregate) {
            "Expanded group ${queryKey.cwd} per-lifecycle aggregates ($aggregatesByLifecycle) disagree with durableAggregate ($durableAggregate)."
        }
        if (durableAggregate.total == 0L) {
            require(durableHead == null) {
                "Empty expanded group ${queryKey.cwd} must have durableHead == null."
            }
            require(!inGroupHeadsPage) {
                "Empty expanded group ${queryKey.cwd} cannot report inGroupHeadsPage == true."
            }
            require(items.isEmpty() && !pageInfo.hasMore) {
                "Empty expanded group ${queryKey.cwd} must have zero items and hasMore == false."
            }
        } else {
            require(durableHead != null) {
                "Non-empty expanded group ${queryKey.cwd} (total=${durableAggregate.total}) requires a complete durableHead."
            }
            require(
                durableHead.cwd == queryKey.cwd &&
                    durableHead.aggregate == durableAggregate &&
                    durableHead.aggregatesByLifecycle == aggregatesByLifecycle,
            ) {
                "Expanded group ${queryKey.cwd} durableHead disagrees with authoritative durableAggregate / aggregatesByLifecycle."
            }
        }
        val effectiveAfter = afterKeyExclusive ?: segment.segmentStartExclusive
        val seenIds = HashSet<AgentId>(items.size)
        var pageAwaitCount = 0L
        var pageErrorCount = 0L
        val pageCountByLifecycle = HashMap<SessionLifecycleKind, Long>(expectedLifecycles.size)
        for (index in items.indices) {
            val item = items[index]
            require(item.durable.cwd == queryKey.cwd) {
                "Expanded group ${queryKey.cwd} item ${item.agentId} has mismatched cwd ${item.durable.cwd}."
            }
            val lifecycleKind = requireNotNull(item.durable.lifecycle?.kind) {
                "Expanded group ${queryKey.cwd} item ${item.agentId} is missing root lifecycle."
            }
            require(queryKey.filter.matches(lifecycleKind)) {
                "Expanded group ${queryKey.cwd} item ${item.agentId} lifecycle $lifecycleKind violates filter ${queryKey.filter}."
            }
            require(seenIds.add(item.agentId)) {
                "Expanded group ${queryKey.cwd} contains duplicate agentId=${item.agentId}."
            }
            if (effectiveAfter != null) {
                require(item.sortKey > effectiveAfter) {
                    "Expanded group ${queryKey.cwd} item sortKey (${item.sortKey}) must be strictly after cursor ($effectiveAfter)."
                }
            }
            if (index > 0) {
                require(items[index - 1].sortKey < item.sortKey) {
                    "Expanded group ${queryKey.cwd} items must be strictly ordered: ${items[index - 1].sortKey} vs ${item.sortKey}."
                }
            }
            val itemUpdatedAt = item.durable.updatedAt
            if (itemUpdatedAt != null) {
                val groupLatest = durableAggregate.latestUpdatedAt
                require(groupLatest != null && itemUpdatedAt <= groupLatest) {
                    "Expanded group ${queryKey.cwd} item ${item.agentId} updatedAt ($itemUpdatedAt) exceeds group latestUpdatedAt ($groupLatest)."
                }
            }
            if (item.durable.durablePhase == DurablePhase.AwaitPending) {
                pageAwaitCount += 1L
            } else if (
                item.durable.durablePhase == DurablePhase.CompletedFailure ||
                item.durable.durablePhase == DurablePhase.CompletedCancelled
            ) {
                pageErrorCount += 1L
            }
            pageCountByLifecycle[lifecycleKind] = (pageCountByLifecycle[lifecycleKind] ?: 0L) + 1L
        }
        require(
            isExpandedPageConsistentWithAggregate(
                items = items,
                effectiveAfter = effectiveAfter,
                hasMore = pageInfo.hasMore,
                pageAwaitCount = pageAwaitCount,
                pageErrorCount = pageErrorCount,
                pageCountByLifecycle = pageCountByLifecycle,
                durableAggregate = durableAggregate,
                aggregatesByLifecycle = aggregatesByLifecycle,
            ),
        ) {
            "Expanded group ${queryKey.cwd} items/pageInfo disagree with authoritative durableAggregate ($durableAggregate)."
        }
    }

    /** Canonical group identity `(environmentId, cwdPath)`. */
    public val cwd: AgentCwd
        get() = queryKey.cwd

    /** Effective exclusive lower bound in `updatedAt DESC NULLS LAST, agentId DESC` order. */
    public val effectiveAfterExclusive: DurableSortKey.UpdatedAtDescAgentKey?
        get() = afterKeyExclusive ?: segment.segmentStartExclusive

    /** `true` iff this expanded group currently has zero matching durable roots under [queryKey.filter]. */
    public val isEmptyGroup: Boolean
        get() = durableAggregate.total == 0L

    /** Strictly ordered root [AgentId]s in this expanded page slice. */
    public val orderedAgentIds: List<AgentId>
        get() = items.map(PersonalSessionGroupPageItem::agentId)

    /** Strictly ordered contiguous prefix entries for `PersonalQueryCoverage`. */
    public val prefixEntries: List<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>
        get() = items.map(PersonalSessionGroupPageItem::prefixEntry)

    /** Atomic [SessionGroupAggregateKey] map derived from [aggregatesByLifecycle]. */
    public val aggregatesByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>
        get() = buildMap(aggregatesByLifecycle.size) {
            for ((lifecycleKind, durableAgg) in aggregatesByLifecycle) {
                put(SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind), durableAgg)
            }
        }

    /** Wraps this expanded page and its aligned personal cut [cut] (`Hq`) into a U02 [QueryReply] (§5.3). */
    public fun toQueryReply(
        cut: AgentWatermark,
    ): QueryReply<PersonalExpandedSessionGroupPage, QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>> = QueryReply(
        snapshot = this,
        cut = cut,
        pageInfo = pageInfo,
    )
}

/**
 * Authoritative whole-query durable metrics across the entire filtered G120
 * [PersonalQueryKey.SessionGroups] scope captured in the exact same primary `REPEATABLE READ READ ONLY`
 * snapshot `Hq` (§5.2, §5.4, U13).
 *
 * Computed strictly over all durable roots matching `(owner, filter, optional environmentId)`
 * independent of group-heads pagination, segment boundaries, or expanded-group selection — never
 * inferred from local page sizes and never summing `distinctGroupCount` or
 * `distinctEnvironmentCount` across lifecycles.
 */
public data class PersonalSessionQueryMetrics(
    public val totalRootCount: Long,
    public val distinctGroupCount: Long,
    public val distinctEnvironmentCount: Long,
    public val durableAwaitCount: Long,
    public val durableErrorCount: Long,
    public val latestUpdatedAt: Instant?,
) {
    init {
        require(totalRootCount >= 0L) {
            "PersonalSessionQueryMetrics.totalRootCount must be non-negative, got $totalRootCount."
        }
        require(distinctGroupCount >= 0L) {
            "PersonalSessionQueryMetrics.distinctGroupCount must be non-negative, got $distinctGroupCount."
        }
        require(distinctEnvironmentCount >= 0L) {
            "PersonalSessionQueryMetrics.distinctEnvironmentCount must be non-negative, got $distinctEnvironmentCount."
        }
        require(durableAwaitCount >= 0L) {
            "PersonalSessionQueryMetrics.durableAwaitCount must be non-negative, got $durableAwaitCount."
        }
        require(durableErrorCount >= 0L) {
            "PersonalSessionQueryMetrics.durableErrorCount must be non-negative, got $durableErrorCount."
        }
        require(distinctGroupCount <= totalRootCount) {
            "PersonalSessionQueryMetrics.distinctGroupCount ($distinctGroupCount) cannot exceed totalRootCount ($totalRootCount)."
        }
        require(distinctEnvironmentCount <= distinctGroupCount) {
            "PersonalSessionQueryMetrics.distinctEnvironmentCount ($distinctEnvironmentCount) cannot exceed distinctGroupCount ($distinctGroupCount)."
        }
        require(durableAwaitCount <= totalRootCount - durableErrorCount) {
            "PersonalSessionQueryMetrics.durableAwaitCount ($durableAwaitCount) + durableErrorCount ($durableErrorCount) " +
                "cannot exceed totalRootCount ($totalRootCount)."
        }
        if (totalRootCount == 0L) {
            require(distinctGroupCount == 0L && distinctEnvironmentCount == 0L && latestUpdatedAt == null) {
                "Zero totalRootCount requires zero distinctGroupCount/distinctEnvironmentCount and null latestUpdatedAt."
            }
        } else {
            require(distinctGroupCount >= 1L && distinctEnvironmentCount >= 1L) {
                "Positive totalRootCount ($totalRootCount) requires >= 1 distinct group and environment."
            }
        }
    }

    public companion object {
        public val Zero: PersonalSessionQueryMetrics = PersonalSessionQueryMetrics(
            totalRootCount = 0L,
            distinctGroupCount = 0L,
            distinctEnvironmentCount = 0L,
            durableAwaitCount = 0L,
            durableErrorCount = 0L,
            latestUpdatedAt = null,
        )
    }
}

/**
 * Authoritative folded durable aggregates for all groups and environment parents touched by one
 * same-RR G120 personal Sessions snapshot (the union of the returned group-heads page and all
 * requested expanded groups, including out-of-page expanded groups and emptied expanded groups)
 * (§5.2, §6.3, U13).
 *
 * Never fabricates headers or counts for unloaded groups from root `D`, and never sums
 * `distinctCwdCount` across lifecycles (environment parents come directly from
 * [RootDurableAggregates.readEnvironmentSessionAggregates]).
 */
public data class PersonalSessionFoldedMetrics(
    public val queryKey: PersonalQueryKey.SessionGroups,
    public val groupAggregatesByCwd: Map<AgentCwd, DurableSessionGroupAggregate>,
    public val atomicGroupAggregatesByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate>,
    public val environmentAggregates: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>,
) {
    init {
        val expectedLifecycles = sessionReadLifecyclesForFilter(queryKey.filter)
        val expectedAtomicKeys = LinkedHashSet<SessionGroupAggregateKey>(groupAggregatesByCwd.size * expectedLifecycles.size)
        val filterEnvId = queryKey.environmentId
        if (filterEnvId != null) {
            val expectedEnvKey = EnvironmentSessionAggregateKey(environmentId = filterEnvId, filter = queryKey.filter)
            require(environmentAggregates.keys == setOf(expectedEnvKey)) {
                "Environment-filtered foldedMetrics must carry exact environment key $expectedEnvKey, got ${environmentAggregates.keys}."
            }
        }
        for ((cwd, groupAggregate) in groupAggregatesByCwd) {
            if (filterEnvId != null) {
                require(cwd.environmentId == filterEnvId) {
                    "Folded group $cwd disagrees with filtered environmentId '$filterEnvId'."
                }
            }
            val envKey = EnvironmentSessionAggregateKey(environmentId = cwd.environmentId, filter = queryKey.filter)
            require(envKey in environmentAggregates) {
                "Folded group $cwd is missing its authoritative environment parent aggregate $envKey."
            }
            val lifecycleAggregates = ArrayList<DurableSessionGroupAggregate>(expectedLifecycles.size)
            for (lifecycleKind in expectedLifecycles) {
                val atomicKey = SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind)
                expectedAtomicKeys.add(atomicKey)
                val atomicAggregate = requireNotNull(atomicGroupAggregatesByKey[atomicKey]) {
                    "Folded group $cwd is missing atomic lifecycle aggregate $atomicKey."
                }
                lifecycleAggregates.add(atomicAggregate)
            }
            val folded = foldSessionReadLifecycleAggregatesOrNull(lifecycleAggregates)
            require(folded != null && folded == groupAggregate) {
                "Folded group $cwd atomic aggregates disagree with groupAggregate ($groupAggregate)."
            }
        }
        require(atomicGroupAggregatesByKey.keys == expectedAtomicKeys) {
            "atomicGroupAggregatesByKey keys (${atomicGroupAggregatesByKey.keys}) must equal expected keys ($expectedAtomicKeys)."
        }
        for ((envKey, _) in environmentAggregates) {
            require(envKey.filter == queryKey.filter) {
                "Environment aggregate key $envKey filter disagrees with queryKey.filter (${queryKey.filter})."
            }
        }
        require(
            areFoldedEnvironmentAggregatesConsistentWithGroups(
                groupAggregatesByCwd = groupAggregatesByCwd,
                environmentAggregates = environmentAggregates,
            ),
        ) {
            "Folded environmentAggregates are inconsistent with loaded groupAggregatesByCwd."
        }
    }

    /** Authoritative durable filtered aggregate for [cwd], or `null` if [cwd] was not loaded in this response. */
    public fun groupAggregateFor(cwd: AgentCwd): DurableSessionGroupAggregate? =
        groupAggregatesByCwd[cwd]

    /** Authoritative durable environment parent aggregate for [environmentId] under [queryKey.filter], if loaded. */
    public fun environmentAggregateFor(environmentId: String): DurableEnvironmentSessionAggregate? =
        if (environmentId.isBlank()) {
            null
        } else {
            environmentAggregates[EnvironmentSessionAggregateKey(environmentId = environmentId, filter = queryKey.filter)]
        }
}

/**
 * Composite U02 [QueryReply] page metadata pairing the optional group-heads [QueryPageInfo] with
 * each expanded group's independent [QueryPageInfo] (§5.3, §5.4).
 */
public data class PersonalSessionReadPageInfo(
    public val groupHeads: QueryPageInfo<DurableSortKey.SessionGroupHeadKey>?,
    public val expandedGroups: Map<PersonalQueryKey.SessionGroupPage, QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>>,
) {
    init {
        require(groupHeads != null || expandedGroups.isNotEmpty()) {
            "PersonalSessionReadPageInfo requires groupHeads pageInfo, at least one expanded group pageInfo, or both."
        }
        require(expandedGroups.size <= ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
            "PersonalSessionReadPageInfo expandedGroups (${expandedGroups.size}) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND}."
        }
    }
}

/**
 * Unified G120 personal-workspace Sessions durable snapshot captured inside ONE primary
 * `REPEATABLE READ READ ONLY` transaction at authoritative 8-lane cut `Hq` (§3.3, §4.5, §5.2–§5.6,
 * §6.3, U13).
 *
 * Combines:
 * - [groupHeads]: optional bounded folded group-heads keyset slice (`latestUpdatedAt DESC NULLS LAST,
 *   environmentId ASC, cwdPath ASC`), preserving its own segment start, cursor anchor, and `PageInfo`;
 * - [expandedPages]: `0..16` strictly ordered expanded group pages (total hydrated agents `<= 200`),
 *   each retaining its own independent segment start, cursor anchor, `PageInfo`, and authoritative
 *   same-RR group header/aggregates (including expanded groups outside [groupHeads] or emptied at `Hq`);
 * - [agentsById]: exact deduplicated same-`Hq` [AgentRead] map (`D + committedTurnClock`, zero
 *   fabricated `L`) for all roots returned across [expandedPages] (at most `200` roots);
 * - [queryMetrics]: authoritative whole-query durable metrics across the entire filtered scope;
 * - [foldedMetrics]: authoritative folded group & environment parent durable metrics across the
 *   exact union of loaded groups (never inferring totals from local pages or fabricating unloaded
 *   group headers from root `D`).
 */
public data class PersonalSessionReadSnapshot(
    public val queryKey: PersonalQueryKey.SessionGroups,
    public val groupHeads: PersonalSessionGroupHeadsSlice?,
    public val expandedPages: List<PersonalExpandedSessionGroupPage>,
    public val agentsById: Map<AgentId, AgentRead>,
    public val queryMetrics: PersonalSessionQueryMetrics,
    public val foldedMetrics: PersonalSessionFoldedMetrics,
) {
    public val totalExpandedAgentCount: Int
    public val expandedPagesByCwd: Map<AgentCwd, PersonalExpandedSessionGroupPage>
    public val expandedPagesByKey: Map<PersonalQueryKey.SessionGroupPage, PersonalExpandedSessionGroupPage>
    public val loadedGroupHeadsByCwd: Map<AgentCwd, PersonalSessionGroupHead>

    init {
        require(groupHeads != null || expandedPages.isNotEmpty()) {
            "PersonalSessionReadSnapshot requires groupHeads, at least one expandedPage, or both."
        }
        require(expandedPages.size <= ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
            "PersonalSessionReadSnapshot expandedPages (${expandedPages.size}) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND}."
        }
        require(agentsById.size <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE) {
            "PersonalSessionReadSnapshot agentsById (${agentsById.size}) exceeds max " +
                "${ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE}."
        }
        require(foldedMetrics.queryKey == queryKey) {
            "foldedMetrics.queryKey (${foldedMetrics.queryKey}) must match queryKey ($queryKey)."
        }
        if (groupHeads != null) {
            require(groupHeads.queryKey == queryKey) {
                "groupHeads.queryKey (${groupHeads.queryKey}) must match queryKey ($queryKey)."
            }
        }

        val headsInPageByCwd = LinkedHashMap<AgentCwd, PersonalSessionGroupHead>(groupHeads?.heads?.size ?: 0)
        val allLoadedHeads = LinkedHashMap<AgentCwd, PersonalSessionGroupHead>()
        val expectedGroupAggCwds = LinkedHashSet<AgentCwd>()
        val expectedEnvKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        queryKey.environmentId?.let { envId ->
            expectedEnvKeys.add(EnvironmentSessionAggregateKey(environmentId = envId, filter = queryKey.filter))
        }
        if (groupHeads != null) {
            for (head in groupHeads.heads) {
                headsInPageByCwd[head.cwd] = head
                allLoadedHeads[head.cwd] = head
                expectedGroupAggCwds.add(head.cwd)
                expectedEnvKeys.add(EnvironmentSessionAggregateKey(head.cwd.environmentId, queryKey.filter))
            }
        }

        val byCwd = LinkedHashMap<AgentCwd, PersonalExpandedSessionGroupPage>(expandedPages.size)
        val byKey = LinkedHashMap<PersonalQueryKey.SessionGroupPage, PersonalExpandedSessionGroupPage>(expandedPages.size)
        val expectedAgentReads = LinkedHashMap<AgentId, AgentRead>()
        var itemCount = 0
        val headsCoversCompleteQuery = groupHeads != null &&
            groupHeads.afterKeyExclusive == null &&
            groupHeads.segment.segmentStartExclusive == null &&
            !groupHeads.pageInfo.hasMore

        for (page in expandedPages) {
            require(page.queryKey.filter == queryKey.filter) {
                "Expanded page ${page.cwd} filter (${page.queryKey.filter}) must match queryKey.filter (${queryKey.filter})."
            }
            if (queryKey.environmentId != null) {
                require(page.cwd.environmentId == queryKey.environmentId) {
                    "Expanded page ${page.cwd} environmentId disagrees with filtered '${queryKey.environmentId}'."
                }
            }
            require(byCwd.put(page.cwd, page) == null) {
                "Duplicate expanded group cwd in PersonalSessionReadSnapshot: ${page.cwd}."
            }
            require(byKey.put(page.queryKey, page) == null) {
                "Duplicate expanded SessionGroupPage in PersonalSessionReadSnapshot: ${page.queryKey}."
            }
            val headInPage = headsInPageByCwd[page.cwd]
            if (headInPage != null) {
                require(page.inGroupHeadsPage) {
                    "Expanded group ${page.cwd} appears in groupHeads slice but reported inGroupHeadsPage == false."
                }
                require(page.durableHead == headInPage) {
                    "Expanded group ${page.cwd} durableHead disagrees with groupHeads slice head."
                }
            } else {
                require(!page.inGroupHeadsPage) {
                    "Expanded group ${page.cwd} reported inGroupHeadsPage == true without appearing in groupHeads slice."
                }
                if (headsCoversCompleteQuery) {
                    require(page.isEmptyGroup) {
                        "Non-empty expanded group ${page.cwd} missing from complete initial groupHeads slice."
                    }
                }
                page.durableHead?.let { outOfPageHead ->
                    allLoadedHeads[page.cwd] = outOfPageHead
                }
            }
            expectedGroupAggCwds.add(page.cwd)
            expectedEnvKeys.add(EnvironmentSessionAggregateKey(page.cwd.environmentId, queryKey.filter))
            itemCount += page.items.size
            require(itemCount <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE) {
                "PersonalSessionReadSnapshot total expanded agents ($itemCount) exceeds max " +
                    "${ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE}."
            }
            for (item in page.items) {
                require(expectedAgentReads.put(item.agentId, item.read) == null) {
                    "Root agent ${item.agentId} cannot belong to multiple distinct session groups in one RR snapshot."
                }
            }
        }
        require(agentsById == expectedAgentReads) {
            "PersonalSessionReadSnapshot.agentsById must exactly match the hydrated items of expandedPages."
        }
        require(foldedMetrics.groupAggregatesByCwd.keys == expectedGroupAggCwds) {
            "foldedMetrics.groupAggregatesByCwd keys (${foldedMetrics.groupAggregatesByCwd.keys}) must equal " +
                "loaded groups ($expectedGroupAggCwds)."
        }
        require(foldedMetrics.environmentAggregates.keys == expectedEnvKeys) {
            "foldedMetrics.environmentAggregates keys (${foldedMetrics.environmentAggregates.keys}) must equal " +
                "expected environments ($expectedEnvKeys)."
        }
        if (groupHeads != null) {
            for ((envKey, headEnvAgg) in groupHeads.environmentAggregates) {
                require(foldedMetrics.environmentAggregates[envKey] == headEnvAgg) {
                    "foldedMetrics environment aggregate for $envKey disagrees with groupHeads.environmentAggregates."
                }
            }
        }
        for ((cwd, head) in allLoadedHeads) {
            require(foldedMetrics.groupAggregatesByCwd[cwd] == head.aggregate) {
                "foldedMetrics group aggregate for $cwd disagrees with loaded head aggregate."
            }
        }
        for (page in expandedPages) {
            require(foldedMetrics.groupAggregatesByCwd[page.cwd] == page.durableAggregate) {
                "foldedMetrics group aggregate for expanded ${page.cwd} disagrees with page.durableAggregate."
            }
        }
        require(
            isSessionQueryMetricsConsistentWithSnapshot(
                queryKey = queryKey,
                groupHeads = groupHeads,
                queryMetrics = queryMetrics,
                foldedMetrics = foldedMetrics,
            ),
        ) {
            "PersonalSessionReadSnapshot queryMetrics ($queryMetrics) disagree with groupHeads / foldedMetrics."
        }

        totalExpandedAgentCount = itemCount
        expandedPagesByCwd = byCwd
        expandedPagesByKey = byKey
        loadedGroupHeadsByCwd = allLoadedHeads
    }

    /** Authoritative non-empty group heads for expanded groups that did NOT appear on [groupHeads]. */
    public val outOfPageExpandedHeadsByCwd: Map<AgentCwd, PersonalSessionGroupHead>
        get() = buildMap {
            for (page in expandedPages) {
                val head = page.durableHead
                if (!page.inGroupHeadsPage && head != null) {
                    put(page.cwd, head)
                }
            }
        }

    /** Expanded groups whose authoritative durable aggregate has `total == 0` under [queryKey.filter]. */
    public val emptyExpandedCwds: Set<AgentCwd>
        get() = buildSet {
            for (page in expandedPages) {
                if (page.isEmptyGroup) {
                    add(page.cwd)
                }
            }
        }

    /** Page info of the optional folded group-heads slice. */
    public val groupHeadsPageInfo: QueryPageInfo<DurableSortKey.SessionGroupHeadKey>?
        get() = groupHeads?.pageInfo

    /** Independent page infos for all requested [expandedPages] in request order. */
    public val expandedPageInfosByKey: Map<PersonalQueryKey.SessionGroupPage, QueryPageInfo<DurableSortKey.UpdatedAtDescAgentKey>>
        get() = buildMap(expandedPages.size) {
            for (page in expandedPages) {
                put(page.queryKey, page.pageInfo)
            }
        }

    /** Composite page metadata combining group-heads and expanded-group [QueryPageInfo]s. */
    public val pageInfo: PersonalSessionReadPageInfo
        get() = PersonalSessionReadPageInfo(
            groupHeads = groupHeads?.pageInfo,
            expandedGroups = expandedPageInfosByKey,
        )

    /** Wraps this same-RR snapshot and its personal 8-lane cut [cut] (`Hq`) into a U02 [QueryReply] (§5.3). */
    public fun toQueryReply(
        cut: AgentWatermark,
    ): QueryReply<PersonalSessionReadSnapshot, PersonalSessionReadPageInfo> = QueryReply(
        snapshot = this,
        cut = cut,
        pageInfo = pageInfo,
    )
}

/** Converts a ready [PersonalSessionReadSnapshot] result into its canonical §5.3 [QueryReply]. */
public fun PersonalQuerySnapshotResult.Ready<PersonalSessionReadSnapshot>.toQueryReply():
    QueryReply<PersonalSessionReadSnapshot, PersonalSessionReadPageInfo> = value.toQueryReply(cut)

/**
 * Lossless outcome of composing a G120 personal Sessions durable read inside an already-open
 * [PersonalQueryContext] (§4.5, §5.3, U13).
 *
 * Preserves [Unauthorized], [PrincipalUnavailable], and [Corrupted] (including exact
 * [ProjectionResyncReason]) without collapsing authorization denials, missing/deleting principals,
 * budget overflows, or corruption into an empty [Ready] page.
 */
public sealed interface PersonalSessionContextReadOutcome {
    public data class Ready(
        public val owner: ProjectionOwner,
        public val snapshot: PersonalSessionReadSnapshot,
    ) : PersonalSessionContextReadOutcome

    /** Caller is not authorized for self-only [AgentAction.Personal] workspace reads (§4.5, §5.3). */
    public data class Unauthorized(
        public val owner: ProjectionOwner,
    ) : PersonalSessionContextReadOutcome

    /** Owner user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalSessionContextReadOutcome

    /** Budget exceeded or same-RR structural/aggregate invariant violation detected; fail closed. */
    public data class Corrupted(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason = ProjectionResyncReason.JournalCorruption,
    ) : PersonalSessionContextReadOutcome
}

/**
 * Same-RR G120 personal-workspace Sessions composer joining [PersonalSessionGroupHeadsReader],
 * [PersonalRootKeysetReader.readSessionGroupPages], [RootDurableAggregates],
 * [PersonalQueryContext.readOwnedAgents], and whole-query durable metrics inside a single
 * [PersonalQuerySnapshot.execute] primary `REPEATABLE READ READ ONLY` transaction (§3.3, §4.5,
 * §5.2–§5.6, §6.3, U13).
 *
 * Invariants:
 * - Executes every query (`Hq`, optional folded group-heads page, batched `1..16` expanded group
 *   pages, single batched `AgentRead` hydration `<= 200` roots, batched missing group & environment
 *   durable aggregates, and whole-query durable metrics) on ONE primary RR RO connection without
 *   per-group SQL loops, secondary transactions, `OFFSET`, Redis reads, `h_resource`, or fabricated `L`.
 * - Supports expanded groups that do not appear in the returned group-heads page (or when
 *   `groupHeads == null`), loading their complete authoritative durable headers & environment parents
 *   from [RootDurableAggregates] without ever inferring full counts from local pages or assembling
 *   unloaded headers from root `D`.
 * - Preserves independent segment starts & continuation anchors for group heads and each expanded
 *   group, rejects unauthorized/cross-owner/deleting callers, behind-watermark cuts, budget overflows,
 *   and same-RR cross-check discrepancies fail-closed.
 */
public object PersonalSessionRead {
    /**
     * Returns a composable [PersonalQueryReader] that executes [readInContext] on the caller's
     * active [PersonalQueryContext], propagating corruption directly to
     * [PersonalQueryReadOutcome.Corrupted] while preserving [PersonalSessionContextReadOutcome.Unauthorized]
     * and [PersonalSessionContextReadOutcome.PrincipalUnavailable] losslessly.
     */
    public fun asPersonalQueryReader(
        request: PersonalSessionReadRequest = PersonalSessionReadRequest(),
    ): PersonalQueryReader<PersonalSessionContextReadOutcome> = PersonalQueryReader { context ->
        when (val outcome = readInContext(context = context, request = request)) {
            is PersonalSessionContextReadOutcome.Corrupted ->
                PersonalQueryReadOutcome.Corrupted(outcome.reason)
            is PersonalSessionContextReadOutcome.Ready,
            is PersonalSessionContextReadOutcome.Unauthorized,
            is PersonalSessionContextReadOutcome.PrincipalUnavailable,
            -> PersonalQueryReadOutcome.Ready(outcome)
        }
    }

    /**
     * Composes the G120 personal Sessions folded group heads, expanded group pages, same-`Hq`
     * [AgentRead]s, authoritative whole-query metrics, and folded group/environment aggregates
     * inside an already-verified primary `REPEATABLE READ READ ONLY` [context].
     */
    public fun readInContext(
        context: PersonalQueryContext,
        request: PersonalSessionReadRequest = PersonalSessionReadRequest(),
    ): PersonalSessionContextReadOutcome {
        val owner = context.owner
        val caller = context.caller
        if (caller.tenantId != owner.tenantId || caller.userId != owner.ownerUserId) {
            return PersonalSessionContextReadOutcome.Unauthorized(owner)
        }
        if (!isAuthorizedPersonalSessionReadCaller(caller)) {
            return PersonalSessionContextReadOutcome.Unauthorized(owner)
        }
        requirePrimaryRepeatableReadOnly(context.connection)

        val scope = ProjectionScope.Personal(owner)
        val queryKey = request.queryKey
        val filter = queryKey.filter
        val expectedLifecycles = sessionReadLifecyclesForFilter(filter)

        val groupHeadsSlice: PersonalSessionGroupHeadsSlice? = if (request.groupHeads == null) {
            null
        } else {
            when (
                val headsOutcome = PersonalSessionGroupHeadsReader.read(
                    context = context,
                    request = request.groupHeads,
                )
            ) {
                is PersonalQueryReadOutcome.Ready -> headsOutcome.value
                is PersonalQueryReadOutcome.Corrupted ->
                    return PersonalSessionContextReadOutcome.Corrupted(scope, headsOutcome.reason)
            }
        }

        val expandedBatch: PersonalSessionGroupKeysetBatch = if (request.expandedGroups.requests.isEmpty()) {
            PersonalSessionGroupKeysetBatch(pages = emptyList())
        } else {
            when (
                val batchResult = PersonalRootKeysetReader.readSessionGroupPages(
                    connection = context.connection,
                    owner = owner,
                    batch = request.expandedGroups,
                )
            ) {
                is PersonalRootKeysetResult.PrincipalUnavailable ->
                    return PersonalSessionContextReadOutcome.PrincipalUnavailable(owner)
                is PersonalRootKeysetResult.Ready -> batchResult.value
            }
        }

        if (!matchesExpandedBatchRequests(request.expandedGroups.requests, expandedBatch)) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }
        if (expandedBatch.totalEntryCount > ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE ||
            expandedBatch.orderedDistinctAgentIds.size > ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE
        ) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val distinctExpandedIds = LinkedHashSet<AgentId>(expandedBatch.orderedDistinctAgentIds.size)
        for (page in expandedBatch.pages) {
            for (entry in page.entries) {
                if (!distinctExpandedIds.add(entry.id)) {
                    return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                }
            }
        }

        val ownedReadsById: Map<AgentId, AgentRead> = if (distinctExpandedIds.isEmpty()) {
            emptyMap()
        } else {
            when (val hydrated = context.readOwnedAgents(distinctExpandedIds)) {
                is PersonalQueryReadOutcome.Ready -> hydrated.value
                is PersonalQueryReadOutcome.Corrupted ->
                    return PersonalSessionContextReadOutcome.Corrupted(scope, hydrated.reason)
            }
        }
        if (ownedReadsById.size != distinctExpandedIds.size) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val headsByCwd = LinkedHashMap<AgentCwd, PersonalSessionGroupHead>(groupHeadsSlice?.heads?.size ?: 0)
        if (groupHeadsSlice != null) {
            for (head in groupHeadsSlice.heads) {
                headsByCwd[head.cwd] = head
            }
        }

        val existingEnvAggregates = groupHeadsSlice?.environmentAggregates ?: emptyMap()
        val missingHeadCwds = LinkedHashSet<AgentCwd>()
        val missingEnvKeys = LinkedHashSet<EnvironmentSessionAggregateKey>()
        queryKey.environmentId?.let { envId ->
            val envKey = EnvironmentSessionAggregateKey(environmentId = envId, filter = filter)
            if (envKey !in existingEnvAggregates) {
                missingEnvKeys.add(envKey)
            }
        }
        for (expandedReq in request.expandedGroups.requests) {
            val cwd = expandedReq.queryKey.cwd
            if (cwd !in headsByCwd) {
                missingHeadCwds.add(cwd)
            }
            val envKey = EnvironmentSessionAggregateKey(environmentId = cwd.environmentId, filter = filter)
            if (envKey !in existingEnvAggregates) {
                missingEnvKeys.add(envKey)
            }
        }

        val missingAtomicGroupKeys = LinkedHashSet<SessionGroupAggregateKey>(missingHeadCwds.size * expectedLifecycles.size)
        for (cwd in missingHeadCwds) {
            for (lifecycleKind in expectedLifecycles) {
                missingAtomicGroupKeys.add(SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind))
            }
        }

        val missingGroupAggregatesByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> =
            if (missingAtomicGroupKeys.isEmpty()) {
                emptyMap()
            } else {
                val budget = RootDurableAggregateBudget(
                    maxSessionGroupKeys = maxOf(RootDurableAggregateMaxKeysPerDimension, missingAtomicGroupKeys.size),
                    maxEnvironmentIds = maxOf(RootDurableAggregateMaxKeysPerDimension, missingEnvKeys.size),
                )
                when (
                    val read = RootDurableAggregates.readSessionGroupAggregates(
                        connection = context.connection,
                        owner = owner,
                        keys = missingAtomicGroupKeys,
                        budget = budget,
                    )
                ) {
                    is PersonalDurableAggregateReadResult.Ready -> read.replacements
                    is PersonalDurableAggregateReadResult.ResyncRequired ->
                        return PersonalSessionContextReadOutcome.Corrupted(scope, read.reason)
                }
            }
        if (missingGroupAggregatesByKey.size != missingAtomicGroupKeys.size ||
            missingGroupAggregatesByKey.keys != missingAtomicGroupKeys
        ) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val missingEnvAggregatesByKey: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate> =
            if (missingEnvKeys.isEmpty()) {
                emptyMap()
            } else {
                val budget = RootDurableAggregateBudget(
                    maxSessionGroupKeys = maxOf(RootDurableAggregateMaxKeysPerDimension, missingAtomicGroupKeys.size),
                    maxEnvironmentIds = maxOf(RootDurableAggregateMaxKeysPerDimension, missingEnvKeys.size),
                )
                when (
                    val read = RootDurableAggregates.readEnvironmentSessionAggregates(
                        connection = context.connection,
                        owner = owner,
                        keys = missingEnvKeys,
                        budget = budget,
                    )
                ) {
                    is PersonalDurableAggregateReadResult.Ready -> read.replacements
                    is PersonalDurableAggregateReadResult.ResyncRequired ->
                        return PersonalSessionContextReadOutcome.Corrupted(scope, read.reason)
                }
            }
        if (missingEnvAggregatesByKey.size != missingEnvKeys.size ||
            missingEnvAggregatesByKey.keys != missingEnvKeys
        ) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val queryMetrics = readAuthoritativeSessionQueryMetricsOrNull(
            connection = context.connection,
            owner = owner,
            queryKey = queryKey,
        ) ?: return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)

        val headsCoversCompleteQuery = groupHeadsSlice != null &&
            groupHeadsSlice.afterKeyExclusive == null &&
            groupHeadsSlice.segment.segmentStartExclusive == null &&
            !groupHeadsSlice.pageInfo.hasMore

        val expandedPages = ArrayList<PersonalExpandedSessionGroupPage>(expandedBatch.pages.size)
        val hydratedAgentsById = LinkedHashMap<AgentId, AgentRead>(distinctExpandedIds.size)
        val foldedGroupAggregates = LinkedHashMap<AgentCwd, DurableSessionGroupAggregate>()
        val foldedAtomicGroupAggregates = LinkedHashMap<SessionGroupAggregateKey, DurableSessionGroupAggregate>()

        if (groupHeadsSlice != null) {
            for (head in groupHeadsSlice.heads) {
                foldedGroupAggregates[head.cwd] = head.aggregate
                for ((lifecycleKind, agg) in head.aggregatesByLifecycle) {
                    foldedAtomicGroupAggregates[SessionGroupAggregateKey(cwd = head.cwd, lifecycleKind = lifecycleKind)] = agg
                }
            }
        }

        for (slice in expandedBatch.pages) {
            val pageKey = slice.queryKey as? PersonalQueryKey.SessionGroupPage
                ?: return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
            val cwd = pageKey.cwd
            val headInPage = headsByCwd[cwd]
            val durableHead: PersonalSessionGroupHead?
            val durableAggregate: DurableSessionGroupAggregate
            val byLifecycle: Map<SessionLifecycleKind, DurableSessionGroupAggregate>
            val inGroupHeadsPage: Boolean

            if (headInPage != null) {
                durableHead = headInPage
                durableAggregate = headInPage.aggregate
                byLifecycle = headInPage.aggregatesByLifecycle
                inGroupHeadsPage = true
            } else {
                val resolvedByLifecycle = LinkedHashMap<SessionLifecycleKind, DurableSessionGroupAggregate>(expectedLifecycles.size)
                for (lifecycleKind in expectedLifecycles) {
                    val atomicKey = SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind)
                    val lifecycleAgg = missingGroupAggregatesByKey[atomicKey]
                        ?: return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                    resolvedByLifecycle[lifecycleKind] = lifecycleAgg
                }
                val folded = foldSessionReadLifecycleAggregatesOrNull(resolvedByLifecycle.values)
                    ?: return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                if (folded.total > 0L && headsCoversCompleteQuery) {
                    return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                }
                durableAggregate = folded
                byLifecycle = resolvedByLifecycle
                durableHead = if (folded.total > 0L) {
                    PersonalSessionGroupHead(
                        cwd = cwd,
                        sortKey = DurableSortKey.SessionGroupHeadKey(
                            latestUpdatedAt = folded.latestUpdatedAt,
                            cwd = cwd,
                        ),
                        aggregate = folded,
                        aggregatesByLifecycle = resolvedByLifecycle,
                    )
                } else {
                    null
                }
                inGroupHeadsPage = false
                foldedGroupAggregates[cwd] = durableAggregate
                for ((lifecycleKind, agg) in resolvedByLifecycle) {
                    foldedAtomicGroupAggregates[SessionGroupAggregateKey(cwd = cwd, lifecycleKind = lifecycleKind)] = agg
                }
            }

            val hydratedPage = hydrateAndVerifyExpandedPageOrNull(
                owner = owner,
                pageKey = pageKey,
                slice = slice,
                ownedReadsById = ownedReadsById,
                durableHead = durableHead,
                durableAggregate = durableAggregate,
                aggregatesByLifecycle = byLifecycle,
                inGroupHeadsPage = inGroupHeadsPage,
            ) ?: return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)

            for (item in hydratedPage.items) {
                if (hydratedAgentsById.put(item.agentId, item.read) != null) {
                    return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
                }
            }
            expandedPages.add(hydratedPage)
        }

        if (hydratedAgentsById.size != ownedReadsById.size || hydratedAgentsById.size > ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val foldedEnvironmentAggregates = LinkedHashMap<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>(
            existingEnvAggregates.size + missingEnvAggregatesByKey.size,
        )
        foldedEnvironmentAggregates.putAll(existingEnvAggregates)
        foldedEnvironmentAggregates.putAll(missingEnvAggregatesByKey)

        if (
            !areFoldedEnvironmentAggregatesConsistentWithGroups(
                groupAggregatesByCwd = foldedGroupAggregates,
                environmentAggregates = foldedEnvironmentAggregates,
            )
        ) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        val foldedMetrics = PersonalSessionFoldedMetrics(
            queryKey = queryKey,
            groupAggregatesByCwd = foldedGroupAggregates,
            atomicGroupAggregatesByKey = foldedAtomicGroupAggregates,
            environmentAggregates = foldedEnvironmentAggregates,
        )

        if (
            !isSessionQueryMetricsConsistentWithSnapshot(
                queryKey = queryKey,
                groupHeads = groupHeadsSlice,
                queryMetrics = queryMetrics,
                foldedMetrics = foldedMetrics,
            )
        ) {
            return PersonalSessionContextReadOutcome.Corrupted(scope, ProjectionResyncReason.JournalCorruption)
        }

        return PersonalSessionContextReadOutcome.Ready(
            owner = owner,
            snapshot = PersonalSessionReadSnapshot(
                queryKey = queryKey,
                groupHeads = groupHeadsSlice,
                expandedPages = expandedPages,
                agentsById = hydratedAgentsById,
                queryMetrics = queryMetrics,
                foldedMetrics = foldedMetrics,
            ),
        )
    }

    /**
     * Executes one authorized G120 personal Sessions read on the caller's already-open primary
     * `REPEATABLE READ READ ONLY` [connection] via [PersonalQuerySnapshot.execute], aligned to
     * authoritative 8-lane `Hq` and optional [minWatermark] (`H_start`) without opening a
     * transaction (§5.3, U13).
     */
    public fun read(
        connection: Connection,
        caller: UserContext,
        request: PersonalSessionReadRequest = PersonalSessionReadRequest(),
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalSessionReadSnapshot> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalSessionReadCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        val executed = PersonalQuerySnapshot.execute(
            connection = connection,
            caller = caller,
            minWatermark = minWatermark,
            reader = asPersonalQueryReader(request),
        )
        return unwrapPersonalSessionSnapshotResult(executed)
    }

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] via
     * [PersonalQuerySnapshot.execute] to execute one authorized G120 personal Sessions read
     * aligned to `Hq` and optional [minWatermark] (`H_start`), rejecting unauthorized callers before
     * acquiring a JDBC connection (§5.3, U13).
     */
    public suspend fun read(
        database: PostgresDatabase,
        caller: UserContext,
        request: PersonalSessionReadRequest = PersonalSessionReadRequest(),
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalSessionReadSnapshot> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalSessionReadCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        val executed = PersonalQuerySnapshot.execute(
            database = database,
            caller = caller,
            minWatermark = minWatermark,
            dispatcher = dispatcher,
            reader = asPersonalQueryReader(request),
        )
        return unwrapPersonalSessionSnapshotResult(executed)
    }
}

/**
 * Same-RR extension on [PersonalQueryContext] for composing G120 personal Sessions reads alongside
 * other personal durable queries inside a single [PersonalQuerySnapshot.execute] call.
 */
public fun PersonalQueryContext.readSessions(
    request: PersonalSessionReadRequest = PersonalSessionReadRequest(),
): PersonalSessionContextReadOutcome = PersonalSessionRead.readInContext(
    context = this,
    request = request,
)

private fun unwrapPersonalSessionSnapshotResult(
    executed: PersonalQuerySnapshotResult<PersonalSessionContextReadOutcome>,
): PersonalQuerySnapshotResult<PersonalSessionReadSnapshot> = when (executed) {
    is PersonalQuerySnapshotResult.Unauthorized -> executed
    is PersonalQuerySnapshotResult.PrincipalUnavailable -> executed
    is PersonalQuerySnapshotResult.BehindMinimumWatermark -> executed
    is PersonalQuerySnapshotResult.Corrupted -> executed
    is PersonalQuerySnapshotResult.Ready -> when (val outcome = executed.value) {
        is PersonalSessionContextReadOutcome.Ready -> PersonalQuerySnapshotResult.Ready(
            owner = executed.owner,
            cut = executed.cut,
            bounds = executed.bounds,
            value = outcome.snapshot,
        )
        is PersonalSessionContextReadOutcome.Unauthorized ->
            PersonalQuerySnapshotResult.Unauthorized(outcome.owner)
        is PersonalSessionContextReadOutcome.PrincipalUnavailable ->
            PersonalQuerySnapshotResult.PrincipalUnavailable(outcome.owner)
        is PersonalSessionContextReadOutcome.Corrupted -> PersonalQuerySnapshotResult.Corrupted(
            scope = outcome.scope,
            reason = outcome.reason,
            currentBounds = executed.bounds,
        )
    }
}

private fun isSessionReadRequestValid(
    queryKey: PersonalQueryKey.SessionGroups,
    groupHeads: PersonalSessionGroupHeadsRequest?,
    expandedRequests: List<PersonalSessionGroupPageRequest>,
): Boolean {
    if (groupHeads == null && expandedRequests.isEmpty()) {
        return false
    }
    if (groupHeads != null && groupHeads.queryKey != queryKey) {
        return false
    }
    if (expandedRequests.size > ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
        return false
    }
    val seenKeys = HashSet<PersonalQueryKey.SessionGroupPage>(expandedRequests.size)
    val seenCwds = HashSet<AgentCwd>(expandedRequests.size)
    var totalLimit = 0L
    for (req in expandedRequests) {
        if (req.queryKey.filter != queryKey.filter) {
            return false
        }
        if (queryKey.environmentId != null && req.queryKey.cwd.environmentId != queryKey.environmentId) {
            return false
        }
        if (!seenKeys.add(req.queryKey) || !seenCwds.add(req.queryKey.cwd)) {
            return false
        }
        totalLimit += req.limit.toLong()
    }
    return totalLimit <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE.toLong()
}

private fun validateSessionReadRequest(
    queryKey: PersonalQueryKey.SessionGroups,
    groupHeads: PersonalSessionGroupHeadsRequest?,
    expandedGroups: PersonalSessionGroupBatchRequest,
) {
    require(groupHeads != null || expandedGroups.requests.isNotEmpty()) {
        "PersonalSessionReadRequest requires groupHeads, at least one expanded group, or both."
    }
    if (groupHeads != null) {
        require(groupHeads.queryKey == queryKey) {
            "PersonalSessionReadRequest.groupHeads.queryKey (${groupHeads.queryKey}) must match queryKey ($queryKey)."
        }
    }
    require(expandedGroups.requests.size <= ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND) {
        "PersonalSessionReadRequest expandedGroups (${expandedGroups.requests.size}) exceeds max " +
            "${ProjectionCoverageBudgets.MAX_SESSION_GROUPS_PER_EXPAND}."
    }
    require(expandedGroups.totalRequestedLimit <= ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE) {
        "PersonalSessionReadRequest totalRequestedLimit (${expandedGroups.totalRequestedLimit}) exceeds max " +
            "${ProjectionCoverageBudgets.MAX_SESSION_AGENTS_PER_RESPONSE}."
    }
    val seenCwds = HashSet<AgentCwd>(expandedGroups.requests.size)
    for (req in expandedGroups.requests) {
        require(req.queryKey.filter == queryKey.filter) {
            "Expanded group ${req.queryKey.cwd} filter (${req.queryKey.filter}) must match queryKey.filter (${queryKey.filter})."
        }
        if (queryKey.environmentId != null) {
            require(req.queryKey.cwd.environmentId == queryKey.environmentId) {
                "Expanded group ${req.queryKey.cwd} environmentId disagrees with queryKey.environmentId '${queryKey.environmentId}'."
            }
        }
        require(seenCwds.add(req.queryKey.cwd)) {
            "Duplicate expanded group cwd in PersonalSessionReadRequest: ${req.queryKey.cwd}."
        }
    }
}

private fun isAuthorizedPersonalSessionReadCaller(caller: UserContext): Boolean {
    if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Personal)) {
        return false
    }
    val bound = currentUserOrNull() ?: return true
    val original = originalAgentCaller()
    if (bound != caller || original != caller) {
        return false
    }
    return original.canAccessAgent(caller, AgentAction.Personal)
}

private fun matchesExpandedBatchRequests(
    requests: List<PersonalSessionGroupPageRequest>,
    batch: PersonalSessionGroupKeysetBatch,
): Boolean {
    if (batch.pages.size != requests.size) {
        return false
    }
    for (index in requests.indices) {
        val req = requests[index]
        val page = batch.pages[index]
        if (page.queryKey != req.queryKey ||
            page.segment != req.segment ||
            page.afterKeyExclusive != req.afterKeyExclusive ||
            page.pageInfo.requestedLimit != req.limit
        ) {
            return false
        }
    }
    return true
}

private fun hydrateAndVerifyExpandedPageOrNull(
    owner: ProjectionOwner,
    pageKey: PersonalQueryKey.SessionGroupPage,
    slice: PersonalRootKeysetSlice,
    ownedReadsById: Map<AgentId, AgentRead>,
    durableHead: PersonalSessionGroupHead?,
    durableAggregate: DurableSessionGroupAggregate,
    aggregatesByLifecycle: Map<SessionLifecycleKind, DurableSessionGroupAggregate>,
    inGroupHeadsPage: Boolean,
): PersonalExpandedSessionGroupPage? {
    val items = ArrayList<PersonalSessionGroupPageItem>(slice.entries.size)
    var pageAwaitCount = 0L
    var pageErrorCount = 0L
    val pageCountByLifecycle = HashMap<SessionLifecycleKind, Long>(aggregatesByLifecycle.size)
    for (entry in slice.entries) {
        val read = ownedReadsById[entry.id] ?: return null
        val identity = read.identity
        if (!identity.isRoot ||
            identity.agentId != entry.id ||
            identity.rootAgentId != entry.id ||
            identity.tenantId != owner.tenantId ||
            identity.ownerUserId != owner.ownerUserId
        ) {
            return null
        }
        val durable = read.durable
        if (durable.cwd != pageKey.cwd || durable.updatedAt != entry.sortKey.updatedAt) {
            return null
        }
        val lifecycleKind = durable.lifecycle?.kind ?: return null
        if (!pageKey.filter.matches(lifecycleKind)) {
            return null
        }
        val itemUpdatedAt = durable.updatedAt
        if (itemUpdatedAt != null) {
            val groupLatest = durableAggregate.latestUpdatedAt ?: return null
            if (itemUpdatedAt > groupLatest) {
                return null
            }
        }
        if (durable.durablePhase == DurablePhase.AwaitPending) {
            pageAwaitCount += 1L
        } else if (
            durable.durablePhase == DurablePhase.CompletedFailure ||
            durable.durablePhase == DurablePhase.CompletedCancelled
        ) {
            pageErrorCount += 1L
        }
        pageCountByLifecycle[lifecycleKind] = (pageCountByLifecycle[lifecycleKind] ?: 0L) + 1L
        items.add(PersonalSessionGroupPageItem(read = read, sortKey = entry.sortKey))
    }

    val effectiveAfter = slice.afterKeyExclusive ?: slice.segment.segmentStartExclusive
    if (
        !isExpandedPageConsistentWithAggregate(
            items = items,
            effectiveAfter = effectiveAfter,
            hasMore = slice.pageInfo.hasMore,
            pageAwaitCount = pageAwaitCount,
            pageErrorCount = pageErrorCount,
            pageCountByLifecycle = pageCountByLifecycle,
            durableAggregate = durableAggregate,
            aggregatesByLifecycle = aggregatesByLifecycle,
        )
    ) {
        return null
    }

    return PersonalExpandedSessionGroupPage(
        queryKey = pageKey,
        segment = slice.segment,
        afterKeyExclusive = slice.afterKeyExclusive,
        items = items,
        pageInfo = slice.pageInfo,
        durableHead = durableHead,
        durableAggregate = durableAggregate,
        aggregatesByLifecycle = aggregatesByLifecycle,
        inGroupHeadsPage = inGroupHeadsPage,
    )
}

private fun isExpandedPageConsistentWithAggregate(
    items: List<PersonalSessionGroupPageItem>,
    effectiveAfter: DurableSortKey.UpdatedAtDescAgentKey?,
    hasMore: Boolean,
    pageAwaitCount: Long,
    pageErrorCount: Long,
    pageCountByLifecycle: Map<SessionLifecycleKind, Long>,
    durableAggregate: DurableSessionGroupAggregate,
    aggregatesByLifecycle: Map<SessionLifecycleKind, DurableSessionGroupAggregate>,
): Boolean {
    val pageSize = items.size.toLong()
    if (durableAggregate.total == 0L) {
        return pageSize == 0L && !hasMore && pageAwaitCount == 0L && pageErrorCount == 0L
    }
    if (pageSize > durableAggregate.total) {
        return false
    }
    if (hasMore && pageSize >= durableAggregate.total) {
        return false
    }
    if (effectiveAfter == null && items.isNotEmpty() && items.first().durable.updatedAt != durableAggregate.latestUpdatedAt) {
        return false
    }
    val completeGroup = effectiveAfter == null && !hasMore
    if (completeGroup) {
        if (pageSize != durableAggregate.total ||
            pageAwaitCount != durableAggregate.durableAwaitCount ||
            pageErrorCount != durableAggregate.durableErrorCount
        ) {
            return false
        }
        for ((lifecycleKind, lifecycleAgg) in aggregatesByLifecycle) {
            val pageLifecycleCount = pageCountByLifecycle[lifecycleKind] ?: 0L
            if (pageLifecycleCount != lifecycleAgg.total) {
                return false
            }
        }
    } else {
        if (pageAwaitCount > durableAggregate.durableAwaitCount ||
            pageErrorCount > durableAggregate.durableErrorCount
        ) {
            return false
        }
        for ((lifecycleKind, lifecycleAgg) in aggregatesByLifecycle) {
            val pageLifecycleCount = pageCountByLifecycle[lifecycleKind] ?: 0L
            if (pageLifecycleCount > lifecycleAgg.total) {
                return false
            }
        }
    }
    return true
}

private fun readAuthoritativeSessionQueryMetricsOrNull(
    connection: Connection,
    owner: ProjectionOwner,
    queryKey: PersonalQueryKey.SessionGroups,
): PersonalSessionQueryMetrics? {
    val sql = buildString {
        append(
            """
            SELECT
                COALESCE(SUM(g.group_total), 0)::bigint AS total_root_count,
                COUNT(*)::bigint AS distinct_group_count,
                COUNT(DISTINCT g.cwd_environment)::bigint AS distinct_env_count,
                COALESCE(SUM(g.group_await), 0)::bigint AS durable_await_count,
                COALESCE(SUM(g.group_error), 0)::bigint AS durable_error_count,
                MAX(g.group_latest) AS latest_updated_at
            FROM (
                SELECT
                    a.cwd_environment,
                    a.cwd_path,
                    COUNT(*)::bigint AS group_total,
                    COUNT(*) FILTER (WHERE a.durable_phase = '$SessionReadAwaitPhaseSql')::bigint AS group_await,
                    COUNT(*) FILTER (
                        WHERE a.durable_phase IN ('$SessionReadFailurePhaseSql', '$SessionReadCancelledPhaseSql')
                    )::bigint AS group_error,
                    MAX(a.updated_at) AS group_latest
                FROM agents AS a
                WHERE a.tenant_id = ?
                  AND a.owner_user_id = ?
                  AND a.parent_agent_id IS NULL
                  AND $SessionReadActiveOwnerGuardSql
                  AND ${sessionReadLifecyclePredicateSql(queryKey.filter)}
            """.trimIndent(),
        )
        if (queryKey.environmentId != null) {
            append("\n      AND a.cwd_environment = ?")
        }
        append('\n')
        append(
            """
                GROUP BY a.cwd_environment, a.cwd_path
            ) AS g
            """.trimIndent(),
        )
    }

    return connection.prepareStatement(sql).use { stmt ->
        var param = 1
        stmt.setString(param++, owner.tenantId.value)
        stmt.setString(param++, owner.ownerUserId.value)
        queryKey.environmentId?.let { envId ->
            stmt.setString(param, envId)
        }
        stmt.executeQuery().use { rows ->
            if (!rows.next()) {
                return null
            }
            val totalRootCount = rows.getLong(1)
            if (rows.wasNull() || totalRootCount < 0L) return null
            val distinctGroupCount = rows.getLong(2)
            if (rows.wasNull() || distinctGroupCount < 0L) return null
            val distinctEnvCount = rows.getLong(3)
            if (rows.wasNull() || distinctEnvCount < 0L) return null
            val durableAwaitCount = rows.getLong(4)
            if (rows.wasNull() || durableAwaitCount < 0L) return null
            val durableErrorCount = rows.getLong(5)
            if (rows.wasNull() || durableErrorCount < 0L) return null
            val latestUpdatedAt = rows.readSessionReadNullableInstant(6)
            if (rows.next()) {
                return null
            }
            if (distinctGroupCount > totalRootCount || distinctEnvCount > distinctGroupCount) {
                return null
            }
            if (durableAwaitCount > totalRootCount - durableErrorCount) {
                return null
            }
            if (queryKey.environmentId != null && distinctEnvCount > 1L) {
                return null
            }
            if (totalRootCount == 0L) {
                if (distinctGroupCount != 0L || distinctEnvCount != 0L || latestUpdatedAt != null) {
                    return null
                }
                return PersonalSessionQueryMetrics.Zero
            }
            if (distinctGroupCount < 1L || distinctEnvCount < 1L) {
                return null
            }
            PersonalSessionQueryMetrics(
                totalRootCount = totalRootCount,
                distinctGroupCount = distinctGroupCount,
                distinctEnvironmentCount = distinctEnvCount,
                durableAwaitCount = durableAwaitCount,
                durableErrorCount = durableErrorCount,
                latestUpdatedAt = latestUpdatedAt,
            )
        }
    }
}

private fun areFoldedEnvironmentAggregatesConsistentWithGroups(
    groupAggregatesByCwd: Map<AgentCwd, DurableSessionGroupAggregate>,
    environmentAggregates: Map<EnvironmentSessionAggregateKey, DurableEnvironmentSessionAggregate>,
): Boolean {
    val nonEmptyCountByEnv = HashMap<String, Long>()
    val awaitByEnv = HashMap<String, Long>()
    val errorByEnv = HashMap<String, Long>()
    val latestByEnv = HashMap<String, Instant?>()
    for ((cwd, agg) in groupAggregatesByCwd) {
        if (agg.total == 0L) {
            continue
        }
        val envId = cwd.environmentId
        nonEmptyCountByEnv[envId] = (nonEmptyCountByEnv[envId] ?: 0L) + 1L
        awaitByEnv[envId] = sessionReadAddExactNonNegativeOrNull(awaitByEnv[envId] ?: 0L, agg.durableAwaitCount)
            ?: return false
        errorByEnv[envId] = sessionReadAddExactNonNegativeOrNull(errorByEnv[envId] ?: 0L, agg.durableErrorCount)
            ?: return false
        latestByEnv[envId] = sessionReadMaxNullableInstant(latestByEnv[envId], agg.latestUpdatedAt)
    }
    for ((envKey, envAgg) in environmentAggregates) {
        val envId = envKey.environmentId
        val loadedNonEmpty = nonEmptyCountByEnv[envId] ?: 0L
        val loadedAwait = awaitByEnv[envId] ?: 0L
        val loadedError = errorByEnv[envId] ?: 0L
        val loadedLatest = latestByEnv[envId]
        if (envAgg.distinctCwdCount < loadedNonEmpty ||
            envAgg.durableAwaitCount < loadedAwait ||
            envAgg.durableErrorCount < loadedError
        ) {
            return false
        }
        if (loadedLatest != null) {
            val envLatest = envAgg.latestUpdatedAt ?: return false
            if (envLatest < loadedLatest) {
                return false
            }
        }
    }
    return true
}

private fun isSessionQueryMetricsConsistentWithSnapshot(
    queryKey: PersonalQueryKey.SessionGroups,
    groupHeads: PersonalSessionGroupHeadsSlice?,
    queryMetrics: PersonalSessionQueryMetrics,
    foldedMetrics: PersonalSessionFoldedMetrics,
): Boolean {
    val filterEnvId = queryKey.environmentId
    if (filterEnvId != null) {
        if (queryMetrics.distinctEnvironmentCount > 1L) {
            return false
        }
        val envAgg = foldedMetrics.environmentAggregateFor(filterEnvId) ?: return false
        if (envAgg.distinctCwdCount != queryMetrics.distinctGroupCount ||
            envAgg.durableAwaitCount != queryMetrics.durableAwaitCount ||
            envAgg.durableErrorCount != queryMetrics.durableErrorCount ||
            envAgg.latestUpdatedAt != queryMetrics.latestUpdatedAt
        ) {
            return false
        }
    }

    var loadedNonEmptyGroups = 0L
    var loadedGroupTotalSum = 0L
    var loadedGroupAwaitSum = 0L
    var loadedGroupErrorSum = 0L
    var loadedGroupLatest: Instant? = null
    for (agg in foldedMetrics.groupAggregatesByCwd.values) {
        if (agg.total == 0L) {
            continue
        }
        loadedNonEmptyGroups += 1L
        loadedGroupTotalSum = sessionReadAddExactNonNegativeOrNull(loadedGroupTotalSum, agg.total) ?: return false
        loadedGroupAwaitSum = sessionReadAddExactNonNegativeOrNull(loadedGroupAwaitSum, agg.durableAwaitCount) ?: return false
        loadedGroupErrorSum = sessionReadAddExactNonNegativeOrNull(loadedGroupErrorSum, agg.durableErrorCount) ?: return false
        loadedGroupLatest = sessionReadMaxNullableInstant(loadedGroupLatest, agg.latestUpdatedAt)
    }
    if (loadedNonEmptyGroups > queryMetrics.distinctGroupCount ||
        loadedGroupTotalSum > queryMetrics.totalRootCount ||
        loadedGroupAwaitSum > queryMetrics.durableAwaitCount ||
        loadedGroupErrorSum > queryMetrics.durableErrorCount
    ) {
        return false
    }
    if (loadedGroupLatest != null) {
        val queryLatest = queryMetrics.latestUpdatedAt ?: return false
        if (loadedGroupLatest > queryLatest) {
            return false
        }
    }

    var loadedNonEmptyEnvs = 0L
    var loadedEnvGroupSum = 0L
    var loadedEnvAwaitSum = 0L
    var loadedEnvErrorSum = 0L
    var loadedEnvLatest: Instant? = null
    for (envAgg in foldedMetrics.environmentAggregates.values) {
        if (envAgg.distinctCwdCount == 0L) {
            continue
        }
        loadedNonEmptyEnvs += 1L
        loadedEnvGroupSum = sessionReadAddExactNonNegativeOrNull(loadedEnvGroupSum, envAgg.distinctCwdCount) ?: return false
        loadedEnvAwaitSum = sessionReadAddExactNonNegativeOrNull(loadedEnvAwaitSum, envAgg.durableAwaitCount) ?: return false
        loadedEnvErrorSum = sessionReadAddExactNonNegativeOrNull(loadedEnvErrorSum, envAgg.durableErrorCount) ?: return false
        loadedEnvLatest = sessionReadMaxNullableInstant(loadedEnvLatest, envAgg.latestUpdatedAt)
    }
    if (loadedNonEmptyEnvs > queryMetrics.distinctEnvironmentCount ||
        loadedEnvGroupSum > queryMetrics.distinctGroupCount ||
        loadedEnvAwaitSum > queryMetrics.durableAwaitCount ||
        loadedEnvErrorSum > queryMetrics.durableErrorCount
    ) {
        return false
    }
    if (loadedEnvLatest != null) {
        val queryLatest = queryMetrics.latestUpdatedAt ?: return false
        if (loadedEnvLatest > queryLatest) {
            return false
        }
    }

    if (groupHeads != null) {
        val headsSize = groupHeads.heads.size.toLong()
        if (headsSize > queryMetrics.distinctGroupCount) {
            return false
        }
        if (groupHeads.pageInfo.hasMore && headsSize >= queryMetrics.distinctGroupCount) {
            return false
        }
        val effectiveHeadsAfter = groupHeads.afterKeyExclusive ?: groupHeads.segment.segmentStartExclusive
        if (effectiveHeadsAfter == null && groupHeads.heads.isNotEmpty()) {
            if (groupHeads.heads.first().sortKey.latestUpdatedAt != queryMetrics.latestUpdatedAt) {
                return false
            }
        }
        if (effectiveHeadsAfter == null && !groupHeads.pageInfo.hasMore) {
            var pageRootSum = 0L
            var pageAwaitSum = 0L
            var pageErrorSum = 0L
            var pageLatest: Instant? = null
            val pageNonEmptyEnvs = HashSet<String>(groupHeads.heads.size)
            for (head in groupHeads.heads) {
                pageRootSum = sessionReadAddExactNonNegativeOrNull(pageRootSum, head.aggregate.total) ?: return false
                pageAwaitSum = sessionReadAddExactNonNegativeOrNull(pageAwaitSum, head.aggregate.durableAwaitCount) ?: return false
                pageErrorSum = sessionReadAddExactNonNegativeOrNull(pageErrorSum, head.aggregate.durableErrorCount) ?: return false
                pageLatest = sessionReadMaxNullableInstant(pageLatest, head.aggregate.latestUpdatedAt)
                pageNonEmptyEnvs.add(head.cwd.environmentId)
            }
            if (headsSize != queryMetrics.distinctGroupCount ||
                pageRootSum != queryMetrics.totalRootCount ||
                pageAwaitSum != queryMetrics.durableAwaitCount ||
                pageErrorSum != queryMetrics.durableErrorCount ||
                pageLatest != queryMetrics.latestUpdatedAt ||
                pageNonEmptyEnvs.size.toLong() != queryMetrics.distinctEnvironmentCount
            ) {
                return false
            }
        }
    }
    return true
}

private fun sessionReadLifecyclesForFilter(filter: RootLifecycleFilter): Set<SessionLifecycleKind> =
    buildSet(3) {
        add(SessionLifecycleKind.Active)
        if (filter.includeScheduled) {
            add(SessionLifecycleKind.Scheduled)
        }
        if (filter.includeArchived) {
            add(SessionLifecycleKind.Archived)
        }
    }

private fun foldSessionReadLifecycleAggregatesOrNull(
    aggregates: Collection<DurableSessionGroupAggregate>,
): DurableSessionGroupAggregate? {
    var total = 0L
    var awaitCount = 0L
    var errorCount = 0L
    var latestUpdatedAt: Instant? = null
    for (aggregate in aggregates) {
        total = sessionReadAddExactNonNegativeOrNull(total, aggregate.total) ?: return null
        awaitCount = sessionReadAddExactNonNegativeOrNull(awaitCount, aggregate.durableAwaitCount) ?: return null
        errorCount = sessionReadAddExactNonNegativeOrNull(errorCount, aggregate.durableErrorCount) ?: return null
        latestUpdatedAt = sessionReadMaxNullableInstant(latestUpdatedAt, aggregate.latestUpdatedAt)
    }
    if (awaitCount > total - errorCount) {
        return null
    }
    if (total == 0L) {
        return if (latestUpdatedAt == null) DurableSessionGroupAggregate.Zero else null
    }
    return DurableSessionGroupAggregate(
        total = total,
        durableAwaitCount = awaitCount,
        durableErrorCount = errorCount,
        latestUpdatedAt = latestUpdatedAt,
    )
}

private fun sessionReadLifecyclePredicateSql(filter: RootLifecycleFilter): String = when {
    !filter.includeArchived && !filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type = '$SessionReadRootActiveTypeSql'"
    !filter.includeArchived && filter.includeScheduled ->
        "a.archived_at IS NULL AND a.session_type IN ('$SessionReadRootActiveTypeSql', '$SessionReadRootScheduledTypeSql')"
    filter.includeArchived && !filter.includeScheduled ->
        "a.session_type IN ('$SessionReadRootActiveTypeSql', '$SessionReadRootArchivedTypeSql')"
    else ->
        "a.session_type IN ('$SessionReadRootActiveTypeSql', '$SessionReadRootScheduledTypeSql', '$SessionReadRootArchivedTypeSql')"
}

private fun sessionReadAddExactNonNegativeOrNull(a: Long, b: Long): Long? {
    if (a < 0L || b < 0L || a > Long.MAX_VALUE - b) {
        return null
    }
    return a + b
}

private fun sessionReadMaxNullableInstant(a: Instant?, b: Instant?): Instant? = when {
    a == null -> b
    b == null -> a
    a >= b -> a
    else -> b
}

private fun ResultSet.readSessionReadNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private val SessionReadAwaitPhaseSql: String = DurablePhase.AwaitPending.wireName
private val SessionReadFailurePhaseSql: String = DurablePhase.CompletedFailure.wireName
private val SessionReadCancelledPhaseSql: String = DurablePhase.CompletedCancelled.wireName
private val SessionReadRootActiveTypeSql: String = AgentSessionType.Active.wireName
private val SessionReadRootScheduledTypeSql: String = AgentSessionType.Scheduled.wireName
private val SessionReadRootArchivedTypeSql: String = AgentSessionType.Archived.wireName

private const val SessionReadActiveOwnerGuardSql: String = """
    EXISTS (
        SELECT 1
        FROM users AS u
        JOIN tenants AS t
          ON t.tenant_id = u.tenant_id
         AND t.deleting_at IS NULL
        WHERE u.tenant_id = a.tenant_id
          AND u.user_id = a.owner_user_id
          AND u.deleting_at IS NULL
    )
"""
