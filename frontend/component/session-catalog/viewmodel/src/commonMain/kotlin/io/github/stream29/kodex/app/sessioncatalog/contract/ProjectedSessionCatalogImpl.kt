package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Instant

private val EmptyEnvironments = MutableStateFlow(emptyList<EnvironmentDescriptor>()).asStateFlow()

public actual fun defaultSessionCatalogEnvironmentsState(): StateFlow<List<EnvironmentDescriptor>> = EmptyEnvironments

public actual fun projectTasksCatalogState(
    snapshot: WorkspaceCatalogProjectionSnapshot,
    previous: TasksCatalogState,
): TasksCatalogState {
    if (!snapshot.ready) {
        return previous.copy(
            groups = null,
            hiddenIdleCount = 0,
            failure = snapshot.failure,
            bucketCounts = null,
            environmentBucketCounts = emptyMap(),
            totalIdleCount = null,
        )
    }

    val filter = RootLifecycleFilter(
        includeArchived = previous.showArchived,
        includeScheduled = previous.showScheduled,
    )
    val activeProjections = collectActiveProjections(snapshot)

    // 1. Live-corrected four-bucket totals across all environments (§5.1–§5.2).
    val totalDurableFour = sumTasksDurableFourBuckets(snapshot.tasksDurableByKey, filter, environmentId = null)
    val exactFourCounts = if (totalDurableFour != null) {
        when (
            val corrected = applyTasksLiveCorrection(
                durableCounts = totalDurableFour,
                activeSet = activeProjections,
                aligned = snapshot.aligned,
                filter = filter,
                environmentId = null,
            )
        ) {
            is AlignedAggregateResult.Exact -> corrected.value
            is AlignedAggregateResult.Unaligned -> null
        }
    } else {
        null
    }

    // 2. Per-environment live-corrected counts and collapsed environment hints (preserving Ask-masked running/await/error).
    val envIds = LinkedHashSet<String>()
    for (key in snapshot.tasksDurableByKey.keys) {
        if (filter.matches(key.lifecycleKind)) envIds.add(key.environmentId)
    }
    for (proj in activeProjections) {
        val kind = proj.durable.lifecycle?.kind ?: continue
        if (proj.identity.isRoot && filter.matches(kind)) envIds.add(proj.durable.cwd.environmentId)
    }
    for (item in snapshot.agents.values) {
        val kind = item.durable.lifecycle?.kind ?: continue
        if (item.identity.isRoot && filter.matches(kind)) envIds.add(item.durable.cwd.environmentId)
    }

    val envBucketCounts = LinkedHashMap<String, DisplayFourBucketCounts>(envIds.size)
    if (snapshot.aligned) {
        for (envId in envIds) {
            val envDurable = sumTasksDurableFourBuckets(snapshot.tasksDurableByKey, filter, environmentId = envId) ?: continue
            val corrected = applyTasksLiveCorrection(
                durableCounts = envDurable,
                activeSet = activeProjections,
                aligned = true,
                filter = filter,
                environmentId = envId,
            )
            if (corrected is AlignedAggregateResult.Exact) {
                envBucketCounts[envId] = corrected.value
            }
        }
    }

    // 3. Project mutually exclusive rows for AwaitingReply > Running > Error > Idle.
    val visibleRootsByBucket = LinkedHashMap<TaskSessionStatus, MutableList<ProjectedAgentItem>>(4)
    for (status in TaskSessionStatus.entries) {
        visibleRootsByBucket[status] = ArrayList()
    }
    for (item in snapshot.agents.values) {
        if (!item.identity.isRoot) continue
        val kind = item.durable.lifecycle?.kind ?: continue
        if (!filter.matches(kind)) continue
        val bucket = item.displayTaskBucket() ?: continue
        visibleRootsByBucket[bucket]?.add(item)
    }

    val activeRootsByBucket = LinkedHashMap<TaskSessionStatus, MutableList<QueryPrefixEntry<AgentId, DurableSortKey.UpdatedAtDescAgentKey>>>(4)
    for (status in TaskSessionStatus.entries) {
        activeRootsByBucket[status] = ArrayList()
    }
    for (proj in activeProjections) {
        if (!proj.identity.isRoot) continue
        val kind = proj.durable.lifecycle?.kind ?: continue
        if (!filter.matches(kind)) continue
        val bucket = proj.displayTaskBucket() ?: continue
        activeRootsByBucket[bucket]?.add(
            QueryPrefixEntry(
                id = proj.identity.agentId,
                sortKey = DurableSortKey.UpdatedAtDescAgentKey.fromDurable(proj.durable),
            ),
        )
    }

    var loadedDistinctIdleIds: Set<AgentId> = emptySet()
    var availableLoadedIdleCount = 0

    val taskGroups = TaskSessionStatus.entries.map { bucket ->
        val partitionKey = PersonalQueryKey.TasksPartition(bucket = bucket, filter = filter, environmentId = null)
        val coverage = snapshot.tasksCoverage[partitionKey]
        val orderedIds: List<AgentId> = if (coverage != null) {
            val excludedIds = LinkedHashSet<AgentId>()
            for (entry in coverage.entries) {
                val item = snapshot.agents[entry.id]
                val lifecycleKind = item?.durable?.lifecycle?.kind
                val stillMatches = item != null &&
                    item.identity.isRoot &&
                    lifecycleKind != null &&
                    filter.matches(lifecycleKind) &&
                    item.displayTaskBucket() == bucket
                if (!stillMatches) {
                    excludedIds.add(entry.id)
                }
            }
            val overlay = if (coverage.mergesActiveSet) {
                activeRootsByBucket[bucket].orEmpty()
            } else {
                emptyList()
            }
            mergeSegmentDisplayOrder(
                coverage = coverage,
                activeOverlayEntries = overlay,
                excludedIds = excludedIds,
            )
        } else {
            visibleRootsByBucket[bucket].orEmpty()
                .sortedBy { DurableSortKey.UpdatedAtDescAgentKey.fromDurable(it.durable) }
                .map { it.agentId }
        }

        val allBucketRows = orderedIds.mapNotNull { id ->
            snapshot.agents[id]?.toCatalogRowOrNull()
        }
        val displayedRows = if (bucket == TaskSessionStatus.Idle) {
            availableLoadedIdleCount = allBucketRows.size
            val capped = allBucketRows.take(previous.idleLimit)
            loadedDistinctIdleIds = capped.mapTo(LinkedHashSet(capped.size)) { it.agentId }
            capped
        } else {
            allBucketRows
        }
        TaskSessionGroup(
            status = bucket,
            rows = displayedRows,
            totalCount = exactFourCounts?.get(bucket)?.total,
        )
    }

    // 4. hiddenIdleCount strictly derived from authoritative full Idle total minus loaded distinct Idle IDs (§6.3).
    val totalIdle = exactFourCounts?.idle?.total
    val hiddenIdleLong = if (totalIdle != null) {
        (totalIdle - loadedDistinctIdleIds.size.toLong()).coerceAtLeast(0L)
    } else {
        (availableLoadedIdleCount - loadedDistinctIdleIds.size).coerceAtLeast(0).toLong()
    }
    val hiddenIdleInt = hiddenIdleLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    return previous.copy(
        groups = taskGroups,
        hiddenIdleCount = hiddenIdleInt,
        failure = snapshot.failure,
        bucketCounts = exactFourCounts,
        environmentBucketCounts = envBucketCounts,
        totalIdleCount = totalIdle,
    )
}

public actual fun projectSessionGroupsState(
    snapshot: WorkspaceCatalogProjectionSnapshot,
    previous: SessionGroupsState,
    focus: SessionGroupFocus?,
): SessionGroupsState {
    if (!snapshot.ready) {
        return previous.copy(
            groups = null,
            pages = emptyMap(),
            failure = snapshot.failure,
            groupAggregates = emptyMap(),
            environmentAggregates = emptyMap(),
            hasMoreGroups = false,
            groupHeadTailKey = null,
            groupPrefixComplete = true,
            pageSegmentBounds = emptyMap(),
        )
    }

    val filter = RootLifecycleFilter(
        includeArchived = previous.showArchived,
        includeScheduled = previous.showScheduled,
    )
    val activeProjections = collectActiveProjections(snapshot)
    val groupsKey = PersonalQueryKey.SessionGroups(filter = filter, environmentId = null)
    val groupsCoverage = snapshot.sessionGroupsCoverage[groupsKey]
    val prefixComplete = snapshot.sessionGroupsPrefixComplete[groupsKey] ?: true

    // 1. Collect candidate `(environmentId, cwdPath)` groups from keyset coverage, durable aggregates, and Segment-0 ActiveSet.
    val candidateCwds = LinkedHashSet<AgentCwd>()
    if (groupsCoverage != null) {
        for (entry in groupsCoverage.entries) candidateCwds.add(entry.id)
    }
    for ((aggKey, agg) in snapshot.sessionGroupsDurableByKey) {
        if (filter.matches(aggKey.lifecycleKind) && agg.total > 0L) {
            candidateCwds.add(aggKey.cwd)
        }
    }
    val includeActiveOverlayForGroupHeads = groupsCoverage == null || groupsCoverage.mergesActiveSet
    if (includeActiveOverlayForGroupHeads) {
        for (proj in activeProjections) {
            val kind = proj.durable.lifecycle?.kind ?: continue
            if (proj.identity.isRoot && filter.matches(kind)) {
                candidateCwds.add(proj.durable.cwd)
            }
        }
    }
    // Fallback when durable aggregates have not yet been hydrated: surface loaded roots by cwd.
    if (candidateCwds.isEmpty()) {
        for (item in snapshot.agents.values) {
            val kind = item.durable.lifecycle?.kind ?: continue
            if (item.identity.isRoot && filter.matches(kind)) {
                candidateCwds.add(item.durable.cwd)
            }
        }
    }

    // 2. Compute per-group live-corrected partitions and DisplaySessionGroupAggregate (§5.2).
    val groupSummariesByCwd = LinkedHashMap<AgentCwd, UnifiedSessionGroupSummary>(candidateCwds.size)
    val displayGroupAggregates = LinkedHashMap<SessionGroupKey, DisplaySessionGroupAggregate>(candidateCwds.size)
    val headKeyByCwd = LinkedHashMap<AgentCwd, DurableSortKey.SessionGroupHeadKey>(candidateCwds.size)

    for (cwd in candidateCwds) {
        val partitions = LinkedHashMap<SessionLifecycleKind, UnifiedSessionGroupPartition>()
        var combinedTotal = 0L
        var combinedRunning = 0L
        var combinedAwait = 0L
        var combinedError = 0L
        var combinedLatest: Instant? = null
        var allLifecyclesExact = snapshot.aligned

        for (kind in SessionLifecycleKind.entries) {
            if (!filter.matches(kind)) continue
            val aggKey = SessionGroupAggregateKey(cwd = cwd, lifecycleKind = kind)
            val durablePart = snapshot.sessionGroupsDurableByKey[aggKey]
            if (durablePart != null) {
                if (durablePart.total == 0L) continue
                when (
                    val corrected = applySessionGroupLiveCorrection(
                        key = aggKey,
                        durableAggregate = durablePart,
                        activeSet = activeProjections,
                        aligned = snapshot.aligned,
                    )
                ) {
                    is AlignedAggregateResult.Exact -> {
                        val v = corrected.value
                        if (v.total > 0L) {
                            partitions[kind] = UnifiedSessionGroupPartition(
                                hasRunning = v.hasRunning,
                                hasError = v.hasError,
                                latestUpdatedAt = v.latestUpdatedAt,
                                hasAwaitingEvent = v.hasAwaitingEvent,
                            )
                            combinedTotal = saturatingAddNonNegative(combinedTotal, v.total)
                            combinedRunning = saturatingAddNonNegative(combinedRunning, v.runningCount)
                            combinedAwait = saturatingAddNonNegative(combinedAwait, v.durableAwaitCount)
                            combinedError = saturatingAddNonNegative(combinedError, v.durableErrorCount)
                            combinedLatest = maxInstant(combinedLatest, v.latestUpdatedAt)
                        }
                    }
                    is AlignedAggregateResult.Unaligned -> {
                        allLifecyclesExact = false
                        val activeInPart = activeProjections.any {
                            it.identity.isRoot && it.durable.cwd == cwd && it.durable.lifecycle?.kind == kind
                        }
                        partitions[kind] = UnifiedSessionGroupPartition(
                            hasRunning = activeInPart || durablePart.durableAwaitCount > 0L,
                            hasError = durablePart.durableErrorCount > 0L,
                            latestUpdatedAt = durablePart.latestUpdatedAt,
                            hasAwaitingEvent = durablePart.durableAwaitCount > 0L,
                        )
                        combinedLatest = maxInstant(combinedLatest, durablePart.latestUpdatedAt)
                    }
                }
            } else {
                // Fallback when durable aggregate for this lifecycle is not yet hydrated: check loaded entities.
                val matchingLoaded = snapshot.agents.values.filter {
                    it.identity.isRoot && it.durable.cwd == cwd && it.durable.lifecycle?.kind == kind
                }
                if (matchingLoaded.isNotEmpty()) {
                    allLifecyclesExact = false
                    val latest = matchingLoaded.mapNotNull { it.durable.updatedAt }.maxOrNull()
                    partitions[kind] = UnifiedSessionGroupPartition(
                        hasRunning = matchingLoaded.any { it.displayRunning },
                        hasError = matchingLoaded.any { it.durable.hasError },
                        latestUpdatedAt = latest,
                        hasAwaitingEvent = matchingLoaded.any { it.durable.awaitingEvent },
                    )
                    combinedLatest = maxInstant(combinedLatest, latest)
                }
            }
        }

        if (partitions.isEmpty()) continue
        val summary = UnifiedSessionGroupSummary(
            environmentId = cwd.environmentId,
            cwd = cwd.path,
            partitions = partitions,
        )
        groupSummariesByCwd[cwd] = summary
        headKeyByCwd[cwd] = DurableSortKey.SessionGroupHeadKey(latestUpdatedAt = combinedLatest, cwd = cwd)
        if (allLifecyclesExact && combinedTotal > 0L) {
            displayGroupAggregates[SessionGroupKey(cwd.environmentId, cwd.path)] = DisplaySessionGroupAggregate(
                total = combinedTotal,
                runningCount = combinedRunning.coerceAtMost(combinedTotal),
                durableAwaitCount = combinedAwait.coerceAtMost(combinedRunning.coerceAtMost(combinedTotal)),
                durableErrorCount = combinedError.coerceAtMost(combinedTotal - combinedAwait.coerceAtMost(combinedTotal)),
                latestUpdatedAt = combinedLatest,
            )
        }
    }

    // Order group heads strictly by keyset order (`latestUpdatedAt DESC NULLS LAST, env ASC, cwd ASC`).
    val orderedGroupSummaries: List<UnifiedSessionGroupSummary> = if (groupsCoverage != null) {
        val coveredCwds = groupsCoverage.entries.mapTo(LinkedHashSet(groupsCoverage.entries.size)) { it.id }
        val activeCwds = activeProjections.mapNotNullTo(LinkedHashSet()) { proj ->
            val kind = proj.durable.lifecycle?.kind ?: return@mapNotNullTo null
            if (proj.identity.isRoot && filter.matches(kind)) proj.durable.cwd else null
        }
        val excludedCwds = groupsCoverage.entries.mapNotNullTo(LinkedHashSet()) { entry ->
            entry.id.takeIf { it !in groupSummariesByCwd }
        }
        val overlayHeadEntries = if (groupsCoverage.mergesActiveSet) {
            headKeyByCwd.entries
                .filter { (cwd, _) -> cwd in groupSummariesByCwd && (cwd in coveredCwds || cwd in activeCwds) }
                .map { (cwd, sortKey) -> QueryPrefixEntry(id = cwd, sortKey = sortKey) }
        } else {
            emptyList()
        }
        val orderedCwds = mergeSegmentDisplayOrder(
            coverage = groupsCoverage,
            activeOverlayEntries = overlayHeadEntries,
            excludedIds = excludedCwds,
        )
        orderedCwds.mapNotNull { cwd -> groupSummariesByCwd[cwd] }
    } else {
        groupSummariesByCwd.values.sortedWith(sessionGroupOrder)
    }

    // 3. Collapsed environment parent display aggregates (true deduplicated distinctCwdCount, §5.2).
    val envAggregates = LinkedHashMap<String, DisplayEnvironmentSessionAggregate>()
    if (snapshot.aligned) {
        val envIds = orderedGroupSummaries.mapTo(LinkedHashSet()) { it.environmentId }
        for ((envKey, _) in snapshot.environmentSessionsDurableByKey) {
            if (envKey.filter == filter) envIds.add(envKey.environmentId)
        }
        for (envId in envIds) {
            val durableEnv = snapshot.environmentSessionsDurableByKey[WorkspaceEnvironmentSessionKey(envId, filter)]
                ?: continue
            when (
                val corrected = applyEnvironmentSessionLiveCorrection(
                    environmentId = envId,
                    durableAggregate = durableEnv,
                    activeSet = activeProjections,
                    aligned = true,
                    filter = filter,
                )
            ) {
                is AlignedAggregateResult.Exact -> envAggregates[envId] = corrected.value
                is AlignedAggregateResult.Unaligned -> Unit
            }
        }
    }

    // 4. Project expanded `(environmentId, cwdPath)` group pages incrementally (zero sibling re-reads).
    val draftState = previous.copy(
        groups = orderedGroupSummaries,
        failure = snapshot.failure,
        groupAggregates = displayGroupAggregates,
        environmentAggregates = envAggregates,
        hasMoreGroups = groupsCoverage?.pageInfo?.hasMore ?: false,
        groupHeadTailKey = groupsCoverage?.pageInfo?.tailKeyInclusive,
        groupPrefixComplete = prefixComplete,
    )

    val pages = LinkedHashMap<SessionGroupKey, SessionGroupRows>()
    val segmentBounds = LinkedHashMap<SessionGroupKey, QuerySegmentBounds<DurableSortKey.UpdatedAtDescAgentKey>>()

    for (group in draftState.visibleGroups.orEmpty()) {
        val key = group.key
        if (!draftState.isEnvironmentExpanded(group.environmentId, focus) ||
            !draftState.isDirectoryExpanded(key, focus)
        ) {
            continue
        }
        val cwd = AgentCwd(group.environmentId, group.cwd)
        val pageKey = PersonalQueryKey.SessionGroupPage(cwd = cwd, filter = filter)
        val pageCoverage = snapshot.sessionGroupPageCoverage[pageKey]

        val orderedIds: List<AgentId>? = if (pageCoverage != null) {
            segmentBounds[key] = pageCoverage.segment
            val excludedIds = LinkedHashSet<AgentId>()
            for (entry in pageCoverage.entries) {
                val item = snapshot.agents[entry.id]
                val kind = item?.durable?.lifecycle?.kind
                val stillMatches = item != null &&
                    item.identity.isRoot &&
                    item.durable.cwd == cwd &&
                    kind != null &&
                    filter.matches(kind)
                if (!stillMatches) excludedIds.add(entry.id)
            }
            val activeOverlay = if (pageCoverage.mergesActiveSet) {
                activeProjections.mapNotNull { proj ->
                    val kind = proj.durable.lifecycle?.kind ?: return@mapNotNull null
                    if (proj.identity.isRoot && proj.durable.cwd == cwd && filter.matches(kind)) {
                        QueryPrefixEntry(
                            id = proj.identity.agentId,
                            sortKey = DurableSortKey.UpdatedAtDescAgentKey.fromDurable(proj.durable),
                        )
                    } else {
                        null
                    }
                }
            } else {
                emptyList()
            }
            mergeSegmentDisplayOrder(
                coverage = pageCoverage,
                activeOverlayEntries = activeOverlay,
                excludedIds = excludedIds,
            )
        } else {
            val loadedForGroup = snapshot.agents.values
                .filter { item ->
                    val kind = item.durable.lifecycle?.kind
                    item.identity.isRoot && item.durable.cwd == cwd && kind != null && filter.matches(kind)
                }
                .sortedBy { DurableSortKey.UpdatedAtDescAgentKey.fromDurable(it.durable) }
                .map { it.agentId }
            if (loadedForGroup.isNotEmpty()) loadedForGroup else null
        }

        if (orderedIds != null) {
            val entries = orderedIds.mapNotNull { id -> snapshot.agents[id]?.toCatalogRowOrNull() }
            val limit = draftState.pageLimit(key)
            val authoritativeTotal = displayGroupAggregates[key]?.total
            val hiddenCount = when {
                authoritativeTotal != null -> {
                    val omittedBeyondLoaded = (authoritativeTotal - entries.size.toLong()).coerceAtLeast(0L)
                    omittedBeyondLoaded.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                pageCoverage?.pageInfo?.hasMore == true -> 1
                else -> (entries.size - limit).coerceAtLeast(0)
            }
            pages[key] = SessionGroupRows(entries = entries, hiddenCount = hiddenCount)
        }
    }

    return draftState.copy(
        pages = pages,
        pageSegmentBounds = segmentBounds,
    )
}

public actual fun createProjectedSessionGroupsViewModel(
    scope: CoroutineScope,
    snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    actions: ProjectedSessionCatalogActions,
    commands: ProjectedCatalogCommands,
    initialFolds: SessionCatalogManualFolds?,
): SessionGroupsViewModel = ProjectedSessionGroupsViewModelImpl(
    scope = scope,
    snapshots = snapshots,
    actions = actions,
    commands = commands,
    initialFolds = initialFolds,
)

public actual fun createProjectedTasksCatalogViewModel(
    scope: CoroutineScope,
    snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    actions: ProjectedSessionCatalogActions,
    commands: ProjectedCatalogCommands,
    initialFolds: TasksCatalogManualFolds?,
): TasksCatalogViewModel = ProjectedTasksCatalogViewModelImpl(
    scope = scope,
    snapshots = snapshots,
    actions = actions,
    commands = commands,
    initialFolds = initialFolds,
)

// -----------------------------------------------------------------------------
// Projection-driven ViewModel implementations (zero ObservedQuerySlot / ReadTicket)
// -----------------------------------------------------------------------------

private class ProjectedSessionGroupsViewModelImpl(
    scope: CoroutineScope,
    private val snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    private val actions: ProjectedSessionCatalogActions,
    private val commands: ProjectedCatalogCommands,
    initialFolds: SessionCatalogManualFolds? = null,
) : SessionGroupsViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val dispatcher = scope.coroutineContext.minusKey(Job)
    private val mounted = Mutex()
    private val manualFolds = createManualFoldPersistence<SessionCatalogManualFolds>()
    private val initialSanitized = initialFolds?.let(::sanitizeProjectedSessionFolds)

    private val localModel = MutableStateFlow(
        if (initialSanitized == null) {
            SessionGroupsState()
        } else {
            SessionGroupsState(
                manualEnvironmentExpansion = initialSanitized.manualEnvironmentExpansion,
                manualExpansion = initialSanitized.manualExpansion,
            )
        },
    )
    private val latestFocus = MutableStateFlow<SessionGroupFocus?>(null)
    private val _state = MutableStateFlow(
        projectSessionGroupsState(snapshots.value, localModel.value, focus = null),
    )

    override val state: StateFlow<SessionGroupsState> = _state.asStateFlow()
    override val environments: StateFlow<List<EnvironmentDescriptor>> = snapshots
        .map { it.environments }
        .distinctUntilChanged()
        .stateIn(
            scope = CoroutineScope(dispatcher + owner),
            started = SharingStarted.Eagerly,
            initialValue = snapshots.value.environments,
        )
    override val localFoldsPersistence: StateFlow<SessionCatalogManualFolds?> = manualFolds.persistence

    private val commandScope = CoroutineScope(dispatcher + owner)

    override suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit) {
        owned {
            mounted.withLock {
                coroutineScope {
                    val focusJob = launch {
                        focus.distinctUntilChanged().collect { nextFocus ->
                            latestFocus.value = nextFocus
                        }
                    }
                    val requestedGroupHeads = LinkedHashSet<RootLifecycleFilter>()
                    val requestedPages = LinkedHashMap<Pair<AgentCwd, RootLifecycleFilter>, Int>()
                    var lastReportedFailure: Throwable? = null

                    try {
                        combine(snapshots, localModel, latestFocus) { snap, local, currentFocus ->
                            Triple(snap, local, currentFocus)
                        }.collect { (snap, local, currentFocus) ->
                            val projected = projectSessionGroupsState(snap, local, currentFocus)
                            _state.value = projected
                            val failure = projected.failure
                            if (failure != null && failure !== lastReportedFailure) {
                                lastReportedFailure = failure
                                onFailure(failure)
                            } else if (failure == null) {
                                lastReportedFailure = null
                            }

                            val filter = RootLifecycleFilter(
                                includeArchived = projected.showArchived,
                                includeScheduled = projected.showScheduled,
                            )
                            val groupsKey = PersonalQueryKey.SessionGroups(filter = filter, environmentId = null)
                            if (groupsKey !in snap.sessionGroupsCoverage && requestedGroupHeads.add(filter)) {
                                launch {
                                    runCommandSilently(onFailure) {
                                        commands.requestSessionGroupsPage(filter = filter)
                                    }
                                }
                            }

                            for (group in projected.visibleGroups.orEmpty()) {
                                val key = group.key
                                if (!projected.isEnvironmentExpanded(group.environmentId, currentFocus) ||
                                    !projected.isDirectoryExpanded(key, currentFocus)
                                ) {
                                    continue
                                }
                                val cwd = AgentCwd(group.environmentId, group.cwd)
                                val pageKey = PersonalQueryKey.SessionGroupPage(cwd = cwd, filter = filter)
                                val pageCoverage = snap.sessionGroupPageCoverage[pageKey]
                                val desiredLimit = projected.pageLimit(key)
                                val reqKey = cwd to filter
                                val alreadyLoadedCount = pageCoverage?.entries?.size ?: 0
                                val hasMore = pageCoverage?.pageInfo?.hasMore ?: true
                                val previousRequested = requestedPages[reqKey] ?: 0
                                if ((pageCoverage == null || (alreadyLoadedCount < desiredLimit && hasMore)) &&
                                    previousRequested < desiredLimit
                                ) {
                                    requestedPages[reqKey] = desiredLimit
                                    val afterKey = pageCoverage?.tailEntry?.sortKey
                                    val fetchCount = (desiredLimit - alreadyLoadedCount).coerceAtLeast(1)
                                        .coerceAtMost(ProjectionCoverageBudgets.MAX_PAGE_SIZE)
                                    launch {
                                        runCommandSilently(onFailure) {
                                            commands.requestSessionGroupPage(
                                                cwd = cwd,
                                                filter = filter,
                                                afterKey = afterKey,
                                                limit = fetchCount,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        focusJob.cancel()
                    }
                }
            }
        }
    }

    override fun refresh() {
        if (!owner.isActive) return
        commandScope.launch {
            runCommandSilently(onFailure = {}) { commands.refreshCatalog() }
        }
    }

    override fun setShowArchived(enabled: Boolean) {
        localModel.update { it.copy(showArchived = enabled) }
        recomputeSync()
    }

    override fun setShowScheduled(enabled: Boolean) {
        localModel.update { it.copy(showScheduled = enabled) }
        recomputeSync()
    }

    override fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?) {
        manualFolds.recordManualEdit {
            val currentProjected = _state.value
            val nextExpanded = !currentProjected.isEnvironmentExpanded(environmentId, focus)
            val updated = localModel.updateAndGet {
                it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion + (environmentId to nextExpanded))
            }
            recomputeSync()
            sanitizeProjectedSessionFolds(
                SessionCatalogManualFolds(updated.manualEnvironmentExpansion, updated.manualExpansion),
            )
        }
    }

    override fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?) {
        manualFolds.recordManualEdit {
            val currentProjected = _state.value
            val nextExpanded = !currentProjected.isDirectoryExpanded(key, focus)
            val updated = localModel.updateAndGet {
                it.copy(manualExpansion = it.manualExpansion + (key to nextExpanded))
            }
            recomputeSync()
            sanitizeProjectedSessionFolds(
                SessionCatalogManualFolds(updated.manualEnvironmentExpansion, updated.manualExpansion),
            )
        }
    }

    override fun restoreManualFolds(folds: SessionCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        val sanitized = sanitizeProjectedSessionFolds(folds)
        localModel.update {
            it.copy(
                manualEnvironmentExpansion = sanitized.manualEnvironmentExpansion,
                manualExpansion = sanitized.manualExpansion,
            )
        }
        recomputeSync()
    }

    override fun showMore(key: SessionGroupKey) {
        localModel.update { it.copy(pageLimits = it.pageLimits + (key to nextProjectedPageLimit(it.pageLimit(key)))) }
        recomputeSync()
    }

    override fun showLess(key: SessionGroupKey) {
        localModel.update { it.copy(pageLimits = it.pageLimits - key) }
        recomputeSync()
    }

    override fun loadMoreGroups() {
        if (!owner.isActive) return
        val current = _state.value
        if (!current.hasMoreGroups) return
        val filter = RootLifecycleFilter(
            includeArchived = current.showArchived,
            includeScheduled = current.showScheduled,
        )
        val afterKey = current.groupHeadTailKey
        commandScope.launch {
            runCommandSilently(onFailure = {}) {
                commands.requestSessionGroupsPage(
                    filter = filter,
                    afterKey = afterKey,
                    limit = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
                )
            }
        }
    }

    override suspend fun open(rootAgentId: AgentId) = owned {
        if (containsVisibleRoot(rootAgentId)) actions.open(rootAgentId)
    }

    override suspend fun rename(rootAgentId: AgentId) = owned {
        if (containsVisibleRoot(rootAgentId)) actions.rename(rootAgentId)
    }

    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = owned {
        val current = _state.value
        val item = snapshots.value.agents[rootAgentId] ?: return@owned
        if (containsVisibleRoot(rootAgentId) && item.projectedArchiveTarget(current.showArchived) == archived) {
            actions.setArchived(rootAgentId, archived)
        }
    }

    override suspend fun requestDelete(rootAgentId: AgentId) = owned {
        val item = snapshots.value.agents[rootAgentId] ?: return@owned
        if (containsVisibleRoot(rootAgentId) && item.isConfirmedIdleForDeletion) {
            actions.requestDelete(rootAgentId)
        }
    }

    override suspend fun requestNewSession(environmentId: String?, cwd: String?) = owned {
        val target = environmentId?.takeIf(String::isNotBlank)
        val status = environments.value.firstOrNull { it.environmentId.value == target }?.status
        check(canStartSessionIn(target, status)) {
            "Cannot start a session: the environment is ${status?.name?.lowercase() ?: "unavailable"}."
        }
        actions.requestNewSession(target, cwd)
    }

    override fun close() = owner.cancel()

    private fun recomputeSync() {
        _state.value = projectSessionGroupsState(snapshots.value, localModel.value, latestFocus.value)
    }

    private fun containsVisibleRoot(id: AgentId): Boolean {
        val current = _state.value
        return current.visibleGroups.orEmpty().asSequence()
            .flatMap { current.visibleEntries(it.key) }
            .any { it.agentId == id }
    }

    private suspend fun owned(block: suspend () -> Unit): Unit = coroutineScope {
        val binding = owner.invokeOnCompletion { cancel() }
        try {
            withContext(dispatcher) {
                owner.ensureActive()
                block()
            }
        } finally {
            binding.dispose()
        }
    }
}

private class ProjectedTasksCatalogViewModelImpl(
    scope: CoroutineScope,
    private val snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    private val actions: ProjectedSessionCatalogActions,
    private val commands: ProjectedCatalogCommands,
    initialFolds: TasksCatalogManualFolds? = null,
) : TasksCatalogViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val dispatcher = scope.coroutineContext.minusKey(Job)
    private val mounted = Mutex()
    private val manualFolds = createManualFoldPersistence<TasksCatalogManualFolds>()

    private val localModel = MutableStateFlow(
        if (initialFolds == null) {
            TasksCatalogState()
        } else {
            TasksCatalogState(manualEnvironmentExpansion = initialFolds.manualEnvironmentExpansion)
        },
    )
    private val _state = MutableStateFlow(
        projectTasksCatalogState(snapshots.value, localModel.value),
    )

    override val state: StateFlow<TasksCatalogState> = _state.asStateFlow()
    override val environments: StateFlow<List<EnvironmentDescriptor>> = snapshots
        .map { it.environments }
        .distinctUntilChanged()
        .stateIn(
            scope = CoroutineScope(dispatcher + owner),
            started = SharingStarted.Eagerly,
            initialValue = snapshots.value.environments,
        )
    override val localFoldsPersistence: StateFlow<TasksCatalogManualFolds?> = manualFolds.persistence

    private val commandScope = CoroutineScope(dispatcher + owner)

    override suspend fun observeTasks(onFailure: (Throwable) -> Unit) {
        owned {
            mounted.withLock {
                coroutineScope {
                    val requestedBuckets = LinkedHashMap<Pair<TaskSessionStatus, RootLifecycleFilter>, Int>()
                    var lastReportedFailure: Throwable? = null

                    combine(snapshots, localModel) { snap, local -> snap to local }
                        .collect { (snap, local) ->
                            val projected = projectTasksCatalogState(snap, local)
                            _state.value = projected
                            val failure = projected.failure
                            if (failure != null && failure !== lastReportedFailure) {
                                lastReportedFailure = failure
                                onFailure(failure)
                            } else if (failure == null) {
                                lastReportedFailure = null
                            }

                            val filter = RootLifecycleFilter(
                                includeArchived = projected.showArchived,
                                includeScheduled = projected.showScheduled,
                            )
                            for (bucket in TaskSessionStatus.entries) {
                                val partitionKey = PersonalQueryKey.TasksPartition(
                                    bucket = bucket,
                                    filter = filter,
                                    environmentId = null,
                                )
                                val coverage = snap.tasksCoverage[partitionKey]
                                val desiredLimit = if (bucket == TaskSessionStatus.Idle) {
                                    projected.idleLimit
                                } else {
                                    ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE
                                }
                                val reqKey = bucket to filter
                                val alreadyLoaded = coverage?.entries?.size ?: 0
                                val hasMore = coverage?.pageInfo?.hasMore ?: true
                                val previousRequested = requestedBuckets[reqKey] ?: 0
                                if ((coverage == null || (bucket == TaskSessionStatus.Idle && alreadyLoaded < desiredLimit && hasMore)) &&
                                    previousRequested < desiredLimit
                                ) {
                                    requestedBuckets[reqKey] = desiredLimit
                                    val afterKey = coverage?.tailEntry?.sortKey
                                    val fetchCount = (desiredLimit - alreadyLoaded).coerceAtLeast(1)
                                        .coerceAtMost(ProjectionCoverageBudgets.MAX_PAGE_SIZE)
                                    launch {
                                        runCommandSilently(onFailure) {
                                            commands.requestTasksBucketPage(
                                                bucket = bucket,
                                                filter = filter,
                                                afterKey = afterKey,
                                                limit = fetchCount,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                }
            }
        }
    }

    override fun refresh() {
        if (!owner.isActive) return
        commandScope.launch {
            runCommandSilently(onFailure = {}) { commands.refreshCatalog() }
        }
    }

    override fun setShowArchived(enabled: Boolean) {
        localModel.update { it.copy(showArchived = enabled) }
        recomputeSync()
    }

    override fun setShowScheduled(enabled: Boolean) {
        localModel.update { it.copy(showScheduled = enabled) }
        recomputeSync()
    }

    override fun toggleEnvironment(key: TaskEnvironmentKey) {
        manualFolds.recordManualEdit {
            val updated = localModel.updateAndGet {
                it.copy(manualEnvironmentExpansion = it.manualEnvironmentExpansion + (key to !it.isEnvironmentExpanded(key)))
            }
            recomputeSync()
            TasksCatalogManualFolds(updated.manualEnvironmentExpansion)
        }
    }

    override fun restoreManualFolds(folds: TasksCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        localModel.update { it.copy(manualEnvironmentExpansion = folds.manualEnvironmentExpansion) }
        recomputeSync()
    }

    override fun showMoreIdle() {
        localModel.update { it.copy(idleLimit = nextProjectedPageLimit(it.idleLimit)) }
        recomputeSync()
    }

    override fun showLessIdle() {
        localModel.update { it.copy(idleLimit = InitialTasksIdleLimit) }
        recomputeSync()
    }

    override suspend fun open(rootAgentId: AgentId) = owned {
        if (containsVisibleRoot(rootAgentId)) actions.open(rootAgentId)
    }

    override suspend fun rename(rootAgentId: AgentId) = owned {
        if (containsVisibleRoot(rootAgentId)) actions.rename(rootAgentId)
    }

    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) = owned {
        val current = _state.value
        val item = snapshots.value.agents[rootAgentId] ?: return@owned
        if (containsVisibleRoot(rootAgentId) && item.projectedArchiveTarget(current.showArchived) == archived) {
            actions.setArchived(rootAgentId, archived)
        }
    }

    override suspend fun requestDelete(rootAgentId: AgentId) = owned {
        val item = snapshots.value.agents[rootAgentId] ?: return@owned
        if (containsVisibleRoot(rootAgentId) && item.isConfirmedIdleForDeletion) {
            actions.requestDelete(rootAgentId)
        }
    }

    override fun close() = owner.cancel()

    private fun recomputeSync() {
        _state.value = projectTasksCatalogState(snapshots.value, localModel.value)
    }

    private fun containsVisibleRoot(id: AgentId): Boolean {
        val current = _state.value
        return current.groups.orEmpty().any { group ->
            group.rows.any { row ->
                row.agentId == id && current.isEnvironmentExpanded(TaskEnvironmentKey(group.status, row.environmentId))
            }
        }
    }

    private suspend fun owned(block: suspend () -> Unit): Unit = coroutineScope {
        val binding = owner.invokeOnCompletion { cancel() }
        try {
            withContext(dispatcher) {
                owner.ensureActive()
                block()
            }
        } finally {
            binding.dispose()
        }
    }
}

// -----------------------------------------------------------------------------
// Private helpers
// -----------------------------------------------------------------------------

private fun collectActiveProjections(snapshot: WorkspaceCatalogProjectionSnapshot): List<AgentProjection> =
    snapshot.activeSet.mapNotNull { id -> snapshot.agents[id]?.projection }

private fun ProjectedAgentItem.toCatalogRowOrNull(): SessionCatalogRow? {
    if (!identity.isRoot) return null
    val lifecycle = durable.lifecycle ?: return null
    return SessionCatalogRow(
        agentId = identity.agentId,
        cwd = durable.cwd.path,
        environmentId = durable.cwd.environmentId,
        lifecycleKind = lifecycle.kind,
    )
}

private fun ProjectedAgentItem.projectedArchiveTarget(showArchived: Boolean): Boolean? {
    if (!identity.isRoot) return null
    return when (durable.lifecycle) {
        SessionLifecycle.Active -> true
        is SessionLifecycle.Archived -> if (showArchived) false else null
        SessionLifecycle.Scheduled, null -> null
    }
}

private fun sumTasksDurableFourBuckets(
    durableByKey: Map<TasksAggregateKey, DurableBucketCounts>,
    filter: RootLifecycleFilter,
    environmentId: String?,
): DurableFourBucketCounts? {
    val totals = LongArray(4)
    val awaits = LongArray(4)
    val errors = LongArray(4)
    for ((key, counts) in durableByKey) {
        if (!filter.matches(key.lifecycleKind)) continue
        if (environmentId != null && key.environmentId != environmentId) continue
        val idx = when (key.bucket) {
            TaskSessionStatus.AwaitingReply -> 0
            TaskSessionStatus.Running -> 1
            TaskSessionStatus.Error -> 2
            TaskSessionStatus.Idle -> 3
        }
        totals[idx] = checkedAddNonNegative(totals[idx], counts.total) ?: return null
        awaits[idx] = checkedAddNonNegative(awaits[idx], counts.durableAwaitCount) ?: return null
        errors[idx] = checkedAddNonNegative(errors[idx], counts.durableErrorCount) ?: return null
    }
    return DurableFourBucketCounts(
        awaitingReply = DurableBucketCounts(totals[0], awaits[0], errors[0]),
        running = DurableBucketCounts(totals[1], awaits[1], errors[1]),
        error = DurableBucketCounts(totals[2], awaits[2], errors[2]),
        idle = DurableBucketCounts(totals[3], awaits[3], errors[3]),
    )
}

private fun checkedAddNonNegative(a: Long, b: Long): Long? =
    if (a > Long.MAX_VALUE - b) null else a + b

private fun saturatingAddNonNegative(a: Long, b: Long): Long =
    if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

private fun maxInstant(current: Instant?, candidate: Instant?): Instant? = when {
    current == null -> candidate
    candidate == null -> current
    candidate > current -> candidate
    else -> current
}

private fun sanitizeProjectedSessionFolds(folds: SessionCatalogManualFolds): SessionCatalogManualFolds =
    SessionCatalogManualFolds(
        manualEnvironmentExpansion = folds.manualEnvironmentExpansion.filterKeys { it.isNotBlank() },
        manualExpansion = folds.manualExpansion.filterKeys { it.isValid() },
    )

private fun nextProjectedPageLimit(limit: Int): Int = limit.coerceAtMost(Int.MAX_VALUE - 25) + 25

private suspend inline fun runCommandSilently(
    onFailure: (Throwable) -> Unit,
    block: suspend () -> Unit,
) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
    }
}
