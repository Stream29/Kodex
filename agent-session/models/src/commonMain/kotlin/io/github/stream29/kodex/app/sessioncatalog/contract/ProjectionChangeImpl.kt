package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.RoleRef
import io.github.stream29.kodex.identity.TenantId

public actual fun boundChangeSetForPersistence(
    changeSet: ProjectionChangeSet,
    encodedByteSize: Int,
    maxBytes: Int,
): ProjectionChangeSet {
    require(encodedByteSize >= 0) { "encodedByteSize must be non-negative (got $encodedByteSize)." }
    require(maxBytes > 0) { "maxBytes must be positive (got $maxBytes)." }
    if (encodedByteSize <= maxBytes || changeSet.resyncMarker != null) {
        return changeSet
    }
    return ProjectionChangeSet(
        changes = listOf(
            ProjectionChange.ScopeResyncRequired(
                scope = changeSet.scope,
                reason = ProjectionResyncReason.ChangeSetSizeLimitExceeded,
            ),
        ),
    )
}

private fun resyncPersonal(
    owner: ProjectionOwner,
    reason: ProjectionResyncReason,
): PersonalBatchFoldResult.ResyncRequired =
    PersonalBatchFoldResult.ResyncRequired(
        scope = ProjectionScope.Personal(owner),
        reason = reason,
    )

private fun isCompatibleDurableAdvance(
    previous: DurableAgentState,
    incoming: DurableAgentState,
): Boolean = when {
    previous.identity != incoming.identity -> false
    incoming.durableVersion > previous.durableVersion -> true
    incoming.durableVersion == previous.durableVersion -> previous == incoming
    else -> false
}

private fun isCompatibleScheduleAdvance(
    previous: ScheduleProjection,
    incoming: ScheduleProjection,
): Boolean = when {
    previous.scheduleId != incoming.scheduleId -> false
    incoming.version > previous.version -> true
    incoming.version == previous.version -> previous == incoming
    else -> false
}

private class ScheduleFoldState(
    var firstPreviousIndexFacts: ScheduleIndexFacts?,
    var earliestObservedVersion: Long?,
    var latestObservedVersion: Long?,
    var current: FoldedScheduleChange,
)

private class ResourceVisibilityAccumulator(
    val owners: LinkedHashSet<ResourceOwner> = LinkedHashSet(),
    val roles: LinkedHashSet<RoleRef> = LinkedHashSet(),
)

private fun affectsScheduleEnvironmentAggregate(
    before: RootIndexFacts,
    after: RootIndexFacts,
): Boolean =
    before.cwd.environmentId != after.cwd.environmentId ||
        before.awaitingEvent != after.awaitingEvent ||
        before.hasError != after.hasError ||
        before.lifecycleKind != after.lifecycleKind

public actual fun foldPersonalChangeEntries(
    owner: ProjectionOwner,
    entries: List<CommittedPersonalChangeEntry>,
): PersonalBatchFoldResult {
    if (entries.isEmpty()) {
        return PersonalBatchFoldResult.Folded(
            FoldedPersonalChangeBatch(
                owner = owner,
                agentChanges = emptyMap(),
                treeRemovals = emptyMap(),
                scheduleChanges = emptyMap(),
                affectedScopes = FoldedAffectedScopes.Empty,
            ),
        )
    }

    val lastPositionByLane = LongArray(AgentProjectionLane.COUNT)
    val rootTransitions = ArrayList<RootIndexTransition>()
    val affectedTasksKeys = LinkedHashSet<TasksAggregateKey>()
    val affectedSubagentParents = LinkedHashSet<AgentId>()
    val affectedScheduleRoots = LinkedHashSet<AgentId>()
    val affectedScheduleEnvs = LinkedHashSet<String>()

    val foldedAgents = LinkedHashMap<AgentId, FoldedAgentChange>()
    val foldedTrees = LinkedHashMap<AgentId, FoldedTreeRemoval>()
    val foldedSchedules = LinkedHashMap<Long, ScheduleFoldState>()

    for (entry in entries) {
        if (entry.owner != owner) {
            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
        }
        val laneIdx = entry.position.lane.index
        if (entry.position.position <= lastPositionByLane[laneIdx]) {
            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
        }
        lastPositionByLane[laneIdx] = entry.position.position

        val resyncMarker = entry.changeSet.resyncMarker
        if (resyncMarker != null) {
            return resyncPersonal(owner, resyncMarker.reason)
        }

        for (change in entry.changeSet.changes) {
            when (change) {
                is ProjectionChange.ScopeResyncRequired ->
                    return resyncPersonal(owner, change.reason)

                is ProjectionChange.ResourceChanged ->
                    return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)

                is ProjectionChange.AgentUpsert -> {
                    val rootId = change.identity.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    // Step 3: collect all intermediate scopes and transitions before folding.
                    if (change.identity.isRoot) {
                        val beforeRoot = change.previousIndexFacts as? RootIndexFacts
                        val afterRoot = change.durable.toRootIndexFactsOrNull()
                            ?: return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        rootTransitions.add(RootIndexTransition(before = beforeRoot, after = afterRoot))
                        if (beforeRoot != null) {
                            affectedTasksKeys.add(beforeRoot.tasksKey)
                            if (affectsScheduleEnvironmentAggregate(beforeRoot, afterRoot)) {
                                affectedScheduleRoots.add(change.identity.agentId)
                                affectedScheduleEnvs.add(beforeRoot.cwd.environmentId)
                                affectedScheduleEnvs.add(afterRoot.cwd.environmentId)
                            }
                        } else if (afterRoot.lifecycleKind == SessionLifecycleKind.Scheduled) {
                            affectedScheduleRoots.add(change.identity.agentId)
                            affectedScheduleEnvs.add(afterRoot.cwd.environmentId)
                        }
                        affectedTasksKeys.add(afterRoot.tasksKey)
                    } else {
                        val parentId = change.identity.parentAgentId
                            ?: return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        affectedSubagentParents.add(parentId)
                    }

                    // Step 4: fold per entity keeping first old contribution, final D, merged clock, lastPosition.
                    val agentId = change.identity.agentId
                    when (val existing = foldedAgents[agentId]) {
                        null -> {
                            foldedAgents[agentId] = FoldedAgentChange.Upsert(
                                identity = change.identity,
                                firstPreviousIndexFacts = change.previousIndexFacts,
                                durable = change.durable,
                                committedTurnClock = change.committedTurnClock,
                                lastPosition = entry.position,
                            )
                        }
                        is FoldedAgentChange.Removed -> {
                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        }
                        is FoldedAgentChange.TurnBindingOnly -> {
                            if (existing.identity != change.identity ||
                                change.previousIndexFacts == null ||
                                change.committedTurnClock.value < existing.committedTurnClock.value
                            ) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            foldedAgents[agentId] = FoldedAgentChange.Upsert(
                                identity = change.identity,
                                firstPreviousIndexFacts = change.previousIndexFacts,
                                durable = change.durable,
                                committedTurnClock = mergeCommittedTurnClock(
                                    existing.committedTurnClock,
                                    change.committedTurnClock,
                                ),
                                lastPosition = entry.position,
                            )
                        }
                        is FoldedAgentChange.Upsert -> {
                            if (!isCompatibleDurableAdvance(existing.durable, change.durable) ||
                                change.previousIndexFacts == null ||
                                change.committedTurnClock.value < existing.committedTurnClock.value
                            ) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            foldedAgents[agentId] = FoldedAgentChange.Upsert(
                                identity = change.identity,
                                firstPreviousIndexFacts = existing.firstPreviousIndexFacts,
                                durable = change.durable,
                                committedTurnClock = mergeCommittedTurnClock(
                                    existing.committedTurnClock,
                                    change.committedTurnClock,
                                ),
                                lastPosition = entry.position,
                            )
                        }
                    }
                }

                is ProjectionChange.AgentRemoved -> {
                    val rootId = change.identity.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    // Step 3: collect pre-deletion scopes before folding.
                    if (change.identity.isRoot) {
                        val beforeRoot = change.previousIndexFacts as? RootIndexFacts
                            ?: return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        rootTransitions.add(RootIndexTransition(before = beforeRoot, after = null))
                        affectedTasksKeys.add(beforeRoot.tasksKey)
                        affectedScheduleRoots.add(change.identity.agentId)
                        affectedScheduleEnvs.add(beforeRoot.cwd.environmentId)
                    } else {
                        val parentId = change.identity.parentAgentId
                            ?: return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        affectedSubagentParents.add(parentId)
                    }

                    // Step 4: deletion absorbs prior updates and stays preserved even when created in this batch.
                    val agentId = change.identity.agentId
                    val firstPrevious: AgentIndexFacts? = when (val existing = foldedAgents[agentId]) {
                        null -> change.previousIndexFacts
                        is FoldedAgentChange.Removed ->
                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        is FoldedAgentChange.TurnBindingOnly -> {
                            if (existing.identity != change.identity) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            change.previousIndexFacts
                        }
                        is FoldedAgentChange.Upsert -> {
                            if (existing.identity != change.identity || change.lastDurableVersion < existing.durable.durableVersion) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            existing.firstPreviousIndexFacts
                        }
                    }
                    foldedAgents[agentId] = FoldedAgentChange.Removed(
                        identity = change.identity,
                        firstPreviousIndexFacts = firstPrevious,
                        lastDurableVersion = change.lastDurableVersion,
                        lastPosition = entry.position,
                    )
                }

                is ProjectionChange.TreeRemoved -> {
                    val rootId = change.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    // Step 3: collect pre-deletion tree scopes before folding.
                    val beforeRoot = change.previousRootIndexFacts
                    rootTransitions.add(RootIndexTransition(before = beforeRoot, after = null))
                    affectedTasksKeys.add(beforeRoot.tasksKey)
                    affectedSubagentParents.add(rootId)
                    affectedScheduleRoots.add(rootId)
                    affectedScheduleEnvs.add(beforeRoot.cwd.environmentId)

                    // Step 4: tree removal absorbs earlier same-tree agent and schedule updates/removals.
                    val firstPreviousRoot: RootIndexFacts? = when (val existingRoot = foldedAgents[rootId]) {
                        null -> beforeRoot
                        is FoldedAgentChange.Removed ->
                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        is FoldedAgentChange.TurnBindingOnly -> {
                            if (!existingRoot.identity.isRoot) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            beforeRoot
                        }
                        is FoldedAgentChange.Upsert -> {
                            if (!existingRoot.identity.isRoot) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            existingRoot.firstPreviousIndexFacts as? RootIndexFacts
                        }
                    }
                    val agentIter = foldedAgents.entries.iterator()
                    while (agentIter.hasNext()) {
                        val (_, folded) = agentIter.next()
                        if (folded.identity.rootAgentId == rootId) {
                            agentIter.remove()
                        }
                    }
                    val scheduleIter = foldedSchedules.entries.iterator()
                    while (scheduleIter.hasNext()) {
                        val (_, scheduleState) = scheduleIter.next()
                        if (scheduleState.current.identity.rootAgentId == rootId) {
                            scheduleIter.remove()
                        }
                    }
                    foldedTrees[rootId] = FoldedTreeRemoval(
                        owner = owner,
                        rootAgentId = rootId,
                        firstPreviousRootIndexFacts = firstPreviousRoot,
                        lastPosition = entry.position,
                    )
                }

                is ProjectionChange.ScheduleUpsert -> {
                    val rootId = change.identity.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    affectedScheduleRoots.add(rootId)
                    val prevFacts = change.previousIndexFacts
                    if (prevFacts != null) {
                        affectedScheduleRoots.add(prevFacts.rootAgentId)
                        affectedScheduleEnvs.add(prevFacts.environmentId)
                    }

                    val scheduleId = change.identity.scheduleId
                    val state = foldedSchedules[scheduleId]
                    if (state == null) {
                        foldedSchedules[scheduleId] = ScheduleFoldState(
                            firstPreviousIndexFacts = prevFacts,
                            earliestObservedVersion = change.projection.version,
                            latestObservedVersion = change.projection.version,
                            current = FoldedScheduleChange.Upsert(
                                identity = change.identity,
                                firstPreviousIndexFacts = prevFacts,
                                projection = change.projection,
                                lastPosition = entry.position,
                            ),
                        )
                    } else {
                        when (val existing = state.current) {
                            is FoldedScheduleChange.Removed -> {
                                if (existing.identity.rootAgentId == change.identity.rootAgentId) {
                                    return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                }
                                val latestVersion = state.latestObservedVersion
                                when {
                                    latestVersion == null || change.projection.version > latestVersion -> {
                                        if (state.earliestObservedVersion == null ||
                                            change.projection.version < state.earliestObservedVersion!!
                                        ) {
                                            state.earliestObservedVersion = change.projection.version
                                        }
                                        state.latestObservedVersion = change.projection.version
                                        state.current = FoldedScheduleChange.Upsert(
                                            identity = change.identity,
                                            firstPreviousIndexFacts = state.firstPreviousIndexFacts,
                                            projection = change.projection,
                                            lastPosition = entry.position,
                                        )
                                    }
                                    change.projection.version == latestVersion -> {
                                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                    }
                                    else -> {
                                        // Earlier pre-transfer upsert from another lane observed after destination removal.
                                        if (existing.lastPosition.lane == entry.position.lane) {
                                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                        }
                                        val earliestVersion = state.earliestObservedVersion
                                        if (earliestVersion == null || change.projection.version < earliestVersion) {
                                            state.earliestObservedVersion = change.projection.version
                                            state.firstPreviousIndexFacts = prevFacts
                                            state.current = existing.copy(firstPreviousIndexFacts = prevFacts)
                                        }
                                    }
                                }
                            }
                            is FoldedScheduleChange.Upsert -> {
                                if (existing.identity.rootAgentId == change.identity.rootAgentId) {
                                    if (!isCompatibleScheduleAdvance(existing.projection, change.projection) ||
                                        prevFacts == null
                                    ) {
                                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                    }
                                    state.latestObservedVersion = change.projection.version
                                    state.current = FoldedScheduleChange.Upsert(
                                        identity = change.identity,
                                        firstPreviousIndexFacts = state.firstPreviousIndexFacts,
                                        projection = change.projection,
                                        lastPosition = entry.position,
                                    )
                                } else if (existing.lastPosition.lane == entry.position.lane) {
                                    if (change.projection.version <= existing.projection.version || prevFacts == null) {
                                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                    }
                                    state.latestObservedVersion = change.projection.version
                                    state.current = FoldedScheduleChange.Upsert(
                                        identity = change.identity,
                                        firstPreviousIndexFacts = state.firstPreviousIndexFacts,
                                        projection = change.projection,
                                        lastPosition = entry.position,
                                    )
                                } else {
                                    when {
                                        change.projection.version > existing.projection.version -> {
                                            if (prevFacts == null) {
                                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                            }
                                            state.latestObservedVersion = change.projection.version
                                            state.current = FoldedScheduleChange.Upsert(
                                                identity = change.identity,
                                                firstPreviousIndexFacts = state.firstPreviousIndexFacts,
                                                projection = change.projection,
                                                lastPosition = entry.position,
                                            )
                                        }
                                        change.projection.version == existing.projection.version -> {
                                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                        }
                                        else -> {
                                            val earliestVersion = state.earliestObservedVersion
                                            if (earliestVersion == null || change.projection.version < earliestVersion) {
                                                state.earliestObservedVersion = change.projection.version
                                                state.firstPreviousIndexFacts = prevFacts
                                                state.current = existing.copy(firstPreviousIndexFacts = prevFacts)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                is ProjectionChange.ScheduleRemoved -> {
                    val rootId = change.identity.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    affectedScheduleRoots.add(rootId)
                    affectedScheduleRoots.add(change.previousIndexFacts.rootAgentId)
                    affectedScheduleEnvs.add(change.previousIndexFacts.environmentId)

                    val scheduleId = change.identity.scheduleId
                    val state = foldedSchedules[scheduleId]
                    if (state == null) {
                        foldedSchedules[scheduleId] = ScheduleFoldState(
                            firstPreviousIndexFacts = change.previousIndexFacts,
                            earliestObservedVersion = null,
                            latestObservedVersion = null,
                            current = FoldedScheduleChange.Removed(
                                identity = change.identity,
                                firstPreviousIndexFacts = change.previousIndexFacts,
                                lastPosition = entry.position,
                            ),
                        )
                    } else {
                        when (val existing = state.current) {
                            is FoldedScheduleChange.Removed -> {
                                if (existing.identity.rootAgentId == change.identity.rootAgentId ||
                                    existing.lastPosition.lane == entry.position.lane
                                ) {
                                    return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                                }
                                // Cross-lane departure from an older root observed after destination removal: keep destination removal.
                            }
                            is FoldedScheduleChange.Upsert -> {
                                if (existing.identity.rootAgentId == change.identity.rootAgentId) {
                                    state.current = FoldedScheduleChange.Removed(
                                        identity = change.identity,
                                        firstPreviousIndexFacts = state.firstPreviousIndexFacts,
                                        lastPosition = entry.position,
                                    )
                                }
                                // Different root: old root's transfer departure observed after destination upsert; keep destination upsert.
                            }
                        }
                    }
                }

                is ProjectionChange.TurnBindingChanged -> {
                    val rootId = change.identity.rootAgentId
                    if (rootId in foldedTrees) {
                        return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                    }
                    val agentId = change.identity.agentId
                    when (val existing = foldedAgents[agentId]) {
                        null -> {
                            foldedAgents[agentId] = FoldedAgentChange.TurnBindingOnly(
                                identity = change.identity,
                                committedTurnClock = change.committedTurnClock,
                                lastPosition = entry.position,
                            )
                        }
                        is FoldedAgentChange.Removed -> {
                            return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                        }
                        is FoldedAgentChange.TurnBindingOnly -> {
                            if (existing.identity != change.identity ||
                                change.committedTurnClock.value < existing.committedTurnClock.value
                            ) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            foldedAgents[agentId] = existing.copy(
                                committedTurnClock = mergeCommittedTurnClock(
                                    existing.committedTurnClock,
                                    change.committedTurnClock,
                                ),
                                lastPosition = entry.position,
                            )
                        }
                        is FoldedAgentChange.Upsert -> {
                            if (existing.identity != change.identity ||
                                change.committedTurnClock.value < existing.committedTurnClock.value
                            ) {
                                return resyncPersonal(owner, ProjectionResyncReason.JournalCorruption)
                            }
                            foldedAgents[agentId] = existing.copy(
                                committedTurnClock = mergeCommittedTurnClock(
                                    existing.committedTurnClock,
                                    change.committedTurnClock,
                                ),
                                lastPosition = entry.position,
                            )
                        }
                    }
                }
            }
        }
    }

    val affectedScopes = FoldedAffectedScopes(
        tasksKeys = affectedTasksKeys,
        sessionGroupHotPaths = classifyAffectedSessionGroupHotPaths(rootTransitions),
        environmentHotPaths = classifyAffectedEnvironmentHotPaths(rootTransitions),
        subagentParentIds = affectedSubagentParents,
        scheduleRootIds = affectedScheduleRoots,
        scheduleEnvironmentIds = affectedScheduleEnvs,
    )

    val finalSchedules = LinkedHashMap<Long, FoldedScheduleChange>(foldedSchedules.size)
    for ((scheduleId, scheduleState) in foldedSchedules) {
        finalSchedules[scheduleId] = scheduleState.current
    }

    return PersonalBatchFoldResult.Folded(
        FoldedPersonalChangeBatch(
            owner = owner,
            agentChanges = foldedAgents,
            treeRemovals = foldedTrees,
            scheduleChanges = finalSchedules,
            affectedScopes = affectedScopes,
        ),
    )
}

public actual fun foldResourceChangeEntries(
    tenantId: TenantId,
    entries: List<CommittedResourceChangeEntry>,
): ResourceBatchFoldResult {
    val scope = ProjectionScope.TenantResource(tenantId)
    if (entries.isEmpty()) {
        return ResourceBatchFoldResult.Folded(
            FoldedResourceChangeBatch(
                tenantId = tenantId,
                affectedByKind = emptyMap(),
                lastPosition = null,
            ),
        )
    }

    var lastPosition = 0L
    val visibilityByKind = LinkedHashMap<ResourceKind, ResourceVisibilityAccumulator>()

    for (entry in entries) {
        if (entry.tenantId != tenantId || entry.position.position <= lastPosition) {
            return ResourceBatchFoldResult.RebuildResourceCoverageRequired(
                scope = scope,
                reason = ProjectionResyncReason.JournalCorruption,
            )
        }
        lastPosition = entry.position.position

        val resyncMarker = entry.changeSet.resyncMarker
        if (resyncMarker != null) {
            return ResourceBatchFoldResult.RebuildResourceCoverageRequired(
                scope = scope,
                reason = resyncMarker.reason,
            )
        }

        for (change in entry.changeSet.changes) {
            when (change) {
                is ProjectionChange.ScopeResyncRequired ->
                    return ResourceBatchFoldResult.RebuildResourceCoverageRequired(
                        scope = scope,
                        reason = change.reason,
                    )
                is ProjectionChange.ResourceChanged -> {
                    if (change.affectedVisibility.tenantId != tenantId) {
                        return ResourceBatchFoldResult.RebuildResourceCoverageRequired(
                            scope = scope,
                            reason = ProjectionResyncReason.JournalCorruption,
                        )
                    }
                    val accumulator = visibilityByKind.getOrPut(change.resourceKind) { ResourceVisibilityAccumulator() }
                    accumulator.owners.addAll(change.affectedVisibility.affectedOwners)
                    accumulator.roles.addAll(change.affectedVisibility.affectedRoles)
                }
                else ->
                    return ResourceBatchFoldResult.RebuildResourceCoverageRequired(
                        scope = scope,
                        reason = ProjectionResyncReason.JournalCorruption,
                    )
            }
        }
    }

    val affectedByKind = LinkedHashMap<ResourceKind, ResourceVisibilityScope>(visibilityByKind.size)
    for ((kind, accumulator) in visibilityByKind) {
        affectedByKind[kind] = ResourceVisibilityScope(
            tenantId = tenantId,
            affectedOwners = accumulator.owners,
            affectedRoles = accumulator.roles,
        )
    }

    return ResourceBatchFoldResult.Folded(
        FoldedResourceChangeBatch(
            tenantId = tenantId,
            affectedByKind = affectedByKind,
            lastPosition = ResourceWatermark(lastPosition),
        ),
    )
}
