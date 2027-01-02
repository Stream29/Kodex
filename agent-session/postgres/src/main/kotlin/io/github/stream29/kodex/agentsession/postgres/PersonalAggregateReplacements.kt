package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkContinuityResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkRange
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAffectedScopes
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAgentChange
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedPersonalChangeBatch
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedScheduleChange
import io.github.stream29.kodex.app.sessioncatalog.contract.HotPathEligibility
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.RootIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.RootLifecycleFilter
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupAggregateKey
import io.github.stream29.kodex.app.sessioncatalog.contract.isMonotonicUpdatedAtStep
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.app.sessioncatalog.contract.toRootIndexFactsOrNull
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyAgentWatermarkContinuity
import java.sql.Connection

/**
 * Validated bounded configuration for composing [RootDurableAggregates], [ChildDurableAggregates],
 * and [ScheduleDurableAggregates] inside a single primary `REPEATABLE READ READ ONLY` snapshot
 * (§2.6 step 5, §5.2, U13).
 */
public data class PersonalAggregateReaderConfig(
    public val environmentFilters: Set<RootLifecycleFilter> = AllRootLifecycleFilters,
    public val rootBudget: RootDurableAggregateBudget = RootDurableAggregateBudget(),
    public val maxAffectedSubagentParents: Int = ChildDurableAggregateMaxParentsPerBatch,
    public val subagentBatchSize: Int = ChildDurableAggregateQueryBatchSize,
    public val maxAffectedScheduleRoots: Int = DefaultMaxScheduleAggregateRoots,
    public val maxAffectedScheduleEnvironments: Int = DefaultMaxScheduleAggregateEnvironments,
    public val scheduleBatchSize: Int = ScheduleDurableAggregateBatchSize,
) {
    init {
        require(environmentFilters.isNotEmpty()) {
            "PersonalAggregateReaderConfig.environmentFilters must not be empty."
        }
        require(maxAffectedSubagentParents > 0) {
            "PersonalAggregateReaderConfig.maxAffectedSubagentParents must be positive, got $maxAffectedSubagentParents."
        }
        require(subagentBatchSize in 1..ChildDurableAggregateQueryBatchSize) {
            "PersonalAggregateReaderConfig.subagentBatchSize must be in 1..$ChildDurableAggregateQueryBatchSize, got $subagentBatchSize."
        }
        require(maxAffectedScheduleRoots >= 1) {
            "PersonalAggregateReaderConfig.maxAffectedScheduleRoots must be >= 1, got $maxAffectedScheduleRoots."
        }
        require(maxAffectedScheduleEnvironments >= 1) {
            "PersonalAggregateReaderConfig.maxAffectedScheduleEnvironments must be >= 1, got $maxAffectedScheduleEnvironments."
        }
        require(scheduleBatchSize in 1..ScheduleDurableAggregateBatchSize) {
            "PersonalAggregateReaderConfig.scheduleBatchSize must be in 1..$ScheduleDurableAggregateBatchSize, got $scheduleBatchSize."
        }
    }

    public companion object {
        public val Default: PersonalAggregateReaderConfig = PersonalAggregateReaderConfig()
    }
}

/**
 * Cut-bound supplier for the §5.2 condition-2 completeness proof governing the monotonic
 * `max(updatedAt)` hot path.
 *
 * Defaults fail-closed to [None] (every affected Sessions group and environment parent receives an
 * authoritative same-RR replacement). [PersonalAggregateReader] only consults this provider after
 * verifying continuous eight-lane `(H_old, H_new]` alignment against `bounds`, and still enforces
 * [HotPathEligibility.MonotonicUpdatedAtOnly] from pre-fold [FoldedAffectedScopes] so a caller can
 * never omit group headers without complete continuous proof.
 */
public fun interface PersonalHotPathProofProvider {
    public fun proofFor(
        owner: ProjectionOwner,
        range: AgentWatermarkRange,
        bounds: AgentWatermarkBounds,
    ): RootHotPathCompletenessProof

    public companion object {
        /** Fail-closed default: never omits any Sessions group or environment header. */
        public val None: PersonalHotPathProofProvider = PersonalHotPathProofProvider { _, _, _ ->
            RootHotPathCompletenessProof.None
        }
    }
}

/**
 * Unified, strongly-typed personal durable aggregate absolute replacement bundle anchored to one
 * verified primary `REPEATABLE READ READ ONLY` cutpoint `H_new = range.newWatermark` (§2.6 step 5,
 * §3.3, §5.2, §6.3).
 *
 * Enforces complete coverage across all pre-fold intermediate keys in [affectedScopes] (including
 * emptied/cleared keys, deleted parents/roots, and cross-group/cross-environment moves), strictly
 * separates deleted/absent entities from zero counts, and permits hot-path group-header omissions
 * exclusively for keys classified as [HotPathEligibility.MonotonicUpdatedAtOnly] with verified
 * completeness proof. Never carries Redis live state or partial replacement sets.
 */
public data class PersonalAggregateReplacements(
    public val owner: ProjectionOwner,
    public val range: AgentWatermarkRange,
    public val affectedScopes: FoldedAffectedScopes,
    public val environmentFilters: Set<RootLifecycleFilter>,
    public val roots: RootDurableAggregateReplacements,
    public val children: ChildDurableAggregateReplacements,
    public val schedules: ScheduleDurableAggregateReplacements,
) {
    init {
        require(environmentFilters.isNotEmpty()) {
            "PersonalAggregateReplacements.environmentFilters must not be empty."
        }
        require(
            hasCompleteReplacementsCoverage(
                affectedScopes = affectedScopes,
                environmentFilters = environmentFilters,
                roots = roots,
                children = children,
                schedules = schedules,
            ),
        ) {
            "PersonalAggregateReplacements failed completeness or monotonic hot-path coverage invariants for $owner at ${range.newWatermark}."
        }
    }

    /** Authoritative 8-lane personal durable cutpoint `H_new` of this replacement bundle. */
    public val cut: AgentWatermark
        get() = range.newWatermark

    /** Starting 8-lane personal durable watermark `H_old` covered by this replacement bundle. */
    public val previousWatermark: AgentWatermark
        get() = range.oldWatermark

    /** True iff `(H_old, H_new]` advanced at least one personal durable lane. */
    public val hasDurableChanges: Boolean
        get() = range.hasDurableChanges

    /** True iff no aggregate dimension had any affected keys in this cut. */
    public val isEmpty: Boolean
        get() = roots.isEmpty && children.isEmpty && schedules.isEmpty

    /** True iff any Sessions group or environment parent used the proven monotonic `max(updatedAt)` hot path. */
    public val hasMonotonicHotPathOmissions: Boolean
        get() = roots.monotonicSessionGroupKeys.isNotEmpty() || roots.monotonicEnvironmentKeys.isNotEmpty()

    public companion object {
        /** Constructs a verified empty replacement bundle anchored to `(owner, range)` when no durable aggregate scope was touched. */
        public fun empty(
            owner: ProjectionOwner,
            range: AgentWatermarkRange,
            environmentFilters: Set<RootLifecycleFilter> = AllRootLifecycleFilters,
        ): PersonalAggregateReplacements = PersonalAggregateReplacements(
            owner = owner,
            range = range,
            affectedScopes = FoldedAffectedScopes.Empty,
            environmentFilters = environmentFilters.toSet(),
            roots = RootDurableAggregateReplacements.Empty,
            children = ChildDurableAggregateReplacements.Empty,
            schedules = ScheduleDurableAggregateReplacements.Empty,
        )
    }
}

/**
 * Detailed outcome of reading all personal durable aggregate absolute replacements inside one
 * caller-owned primary `REPEATABLE READ READ ONLY` transaction (§2.6 step 5, §5.2, U13).
 *
 * Preserves [PrincipalUnavailable] distinctly from [ResyncRequired] while failing closed when
 * adapted to U11's [PersonalDurableAggregateReadResult]. Never yields partial replacements.
 */
public sealed interface PersonalAggregateReadResult {
    /** Complete, H_new-aligned durable absolute replacements across Tasks, Sessions, Subagents, and Schedules. */
    public data class Ready(
        public val replacements: PersonalAggregateReplacements,
    ) : PersonalAggregateReadResult

    /** Owner or tenant is missing, deleting (`deleting_at IS NOT NULL`), or has an invalid role. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalAggregateReadResult

    /** Discontinuity, alignment mismatch, budget overflow without truncation, or structural corruption. */
    public data class ResyncRequired(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
    ) : PersonalAggregateReadResult

    /** Adapts this outcome to U11's [PersonalDurableAggregateReadResult], failing closed on [PrincipalUnavailable]. */
    public fun toPersonalDurableAggregateReadResult(): PersonalDurableAggregateReadResult<PersonalAggregateReplacements> =
        when (this) {
            is Ready -> PersonalDurableAggregateReadResult.Ready(replacements)
            is ResyncRequired -> PersonalDurableAggregateReadResult.ResyncRequired(reason)
            is PrincipalUnavailable -> PersonalDurableAggregateReadResult.ResyncRequired(
                ProjectionResyncReason.JournalCorruption,
            )
        }
}

/**
 * Canonical U13 [PersonalDurableAggregateReader] binding for U11 ([PersonalProjectionReader]) and
 * U12 (`WorkspaceOwnerObserver` / `JointProjectionReader` / `PersonalProjectionPump`).
 *
 * Composes strictly on the caller's existing primary `REPEATABLE READ READ ONLY` [Connection] with
 * zero additional SQL:
 * 1. [ScheduleDurableAggregates.readAffected] (owner-scoped schedules + active principal verification),
 * 2. [RootDurableAggregates.readAffectedRootAggregates] (Tasks four-bucket counts, Sessions groups,
 *    and deduplicated Sessions environment parents with guarded §5.2 monotonic `max(updatedAt)` hot path),
 * 3. [ChildDurableAggregates.readAffectedChildAggregates] (direct-parent `childCount` and
 *    `durableAwaitCount`, separating zero-child parents from deleted parents).
 *
 * Verifies `(owner, range, bounds, folded, H_new)` alignment before reading, cross-checks snapshot
 * consistency and complete pre-fold key coverage after reading, and fails closed on any principal
 * unavailability, discontinuity, budget overflow, or corruption without emitting partial results.
 */
public class PersonalAggregateReader(
    public val config: PersonalAggregateReaderConfig = PersonalAggregateReaderConfig.Default,
    private val hotPathProofProvider: PersonalHotPathProofProvider = PersonalHotPathProofProvider.None,
) : PersonalDurableAggregateReader<PersonalAggregateReplacements> {
    public override fun readAffectedAggregates(
        connection: Connection,
        owner: ProjectionOwner,
        range: AgentWatermarkRange,
        bounds: AgentWatermarkBounds,
        folded: FoldedPersonalChangeBatch,
    ): PersonalDurableAggregateReadResult<PersonalAggregateReplacements> =
        readDetailed(
            connection = connection,
            owner = owner,
            range = range,
            bounds = bounds,
            folded = folded,
        ).toPersonalDurableAggregateReadResult()

    /**
     * Executes the complete same-connection composite aggregate read, preserving
     * [PersonalAggregateReadResult.PrincipalUnavailable] distinctly for direct callers.
     */
    public fun readDetailed(
        connection: Connection,
        owner: ProjectionOwner,
        range: AgentWatermarkRange,
        bounds: AgentWatermarkBounds,
        folded: FoldedPersonalChangeBatch,
    ): PersonalAggregateReadResult {
        requireOpenTransactionConnection(connection, "before reading personal durable aggregates")

        val scope = ProjectionScope.Personal(owner)
        val alignmentFailure = validateCutAndFoldedAlignment(
            owner = owner,
            range = range,
            bounds = bounds,
            folded = folded,
        )
        if (alignmentFailure != null) {
            return PersonalAggregateReadResult.ResyncRequired(
                scope = scope,
                reason = alignmentFailure,
            )
        }

        val affectedScopes = folded.affectedScopes
        val filters = config.environmentFilters.toSet()

        // 1. Read schedules first so missing/deleting personal principals surface distinctly as PrincipalUnavailable.
        val scheduleOutcome = ScheduleDurableAggregates.readAffected(
            connection = connection,
            owner = owner,
            affectedScopes = affectedScopes,
            maxRoots = config.maxAffectedScheduleRoots,
            maxEnvironments = config.maxAffectedScheduleEnvironments,
            batchSize = config.scheduleBatchSize,
        )
        requireOpenTransactionConnection(connection, "after reading schedule durable aggregates")
        val scheduleReplacements = when (scheduleOutcome) {
            is ScheduleDurableAggregateReadResult.PrincipalUnavailable ->
                return PersonalAggregateReadResult.PrincipalUnavailable(owner)
            is ScheduleDurableAggregateReadResult.ResyncRequired ->
                return PersonalAggregateReadResult.ResyncRequired(
                    scope = scope,
                    reason = scheduleOutcome.reason,
                )
            is ScheduleDurableAggregateReadResult.Ready -> {
                if (scheduleOutcome.owner != owner) {
                    return PersonalAggregateReadResult.ResyncRequired(
                        scope = scope,
                        reason = ProjectionResyncReason.JournalCorruption,
                    )
                }
                scheduleOutcome.replacements
            }
        }

        // 2. Guard any caller hot-path proof with verified (owner, range, bounds) continuity and pre-fold eligibility.
        val effectiveHotPathProof = GuardedMonotonicHotPathProof(
            affectedScopes = affectedScopes,
            delegate = hotPathProofProvider.proofFor(owner, range, bounds),
        )
        val rootOutcome = RootDurableAggregates.readAffectedRootAggregates(
            connection = connection,
            owner = owner,
            affectedScopes = affectedScopes,
            hotPathProof = effectiveHotPathProof,
            environmentFilters = filters,
            budget = config.rootBudget,
        )
        requireOpenTransactionConnection(connection, "after reading root durable aggregates")
        val rootReplacements = when (rootOutcome) {
            is PersonalDurableAggregateReadResult.ResyncRequired ->
                return PersonalAggregateReadResult.ResyncRequired(
                    scope = scope,
                    reason = rootOutcome.reason,
                )
            is PersonalDurableAggregateReadResult.Ready -> rootOutcome.replacements
        }

        // 3. Read direct-parent Subagents durable aggregates (`childCount`, `durableAwaitCount`).
        val childOutcome = ChildDurableAggregates.readAffectedChildAggregates(
            connection = connection,
            owner = owner,
            affectedScopes = affectedScopes,
            maxAffectedParents = config.maxAffectedSubagentParents,
            batchSize = config.subagentBatchSize,
        )
        requireOpenTransactionConnection(connection, "after reading direct-child durable aggregates")
        val childReplacements = when (childOutcome) {
            is PersonalDurableAggregateReadResult.ResyncRequired ->
                return PersonalAggregateReadResult.ResyncRequired(
                    scope = scope,
                    reason = childOutcome.reason,
                )
            is PersonalDurableAggregateReadResult.Ready -> childOutcome.replacements
        }

        // 4. Verify complete pre-fold key coverage, hot-path proof honesty, and folded-vs-table snapshot consistency.
        if (!hasCompleteReplacementsCoverage(
                affectedScopes = affectedScopes,
                environmentFilters = filters,
                roots = rootReplacements,
                children = childReplacements,
                schedules = scheduleReplacements,
            ) ||
            !verifyMonotonicOmissionsWereProven(
                roots = rootReplacements,
                proof = effectiveHotPathProof,
            ) ||
            !verifySnapshotConsistentWithFolded(
                folded = folded,
                children = childReplacements,
                schedules = scheduleReplacements,
            )
        ) {
            return PersonalAggregateReadResult.ResyncRequired(
                scope = scope,
                reason = ProjectionResyncReason.JournalCorruption,
            )
        }

        return PersonalAggregateReadResult.Ready(
            PersonalAggregateReplacements(
                owner = owner,
                range = range,
                affectedScopes = affectedScopes,
                environmentFilters = filters,
                roots = rootReplacements,
                children = childReplacements,
                schedules = scheduleReplacements,
            ),
        )
    }

    public companion object {
        /**
         * Canonical default [PersonalDurableAggregateReader] binding for U11/U12: fail-closed on
         * monotonic hot-path omissions ([PersonalHotPathProofProvider.None]), standard bounded
         * budgets, covering all four [AllRootLifecycleFilters], direct children, and schedules.
         */
        public val Default: PersonalAggregateReader = PersonalAggregateReader()
    }
}

private fun requireOpenTransactionConnection(
    connection: Connection,
    phase: String,
) {
    check(!connection.isClosed) {
        "Personal durable aggregate read requires an open JDBC connection ($phase)."
    }
    check(!connection.autoCommit) {
        "Personal durable aggregate read requires an active primary REPEATABLE READ READ ONLY transaction ($phase)."
    }
}

private class GuardedMonotonicHotPathProof(
    private val affectedScopes: FoldedAffectedScopes,
    private val delegate: RootHotPathCompletenessProof,
) : RootHotPathCompletenessProof {
    val approvedSessionGroupKeys: MutableSet<SessionGroupAggregateKey> = LinkedHashSet()
    val approvedEnvironmentKeys: MutableSet<EnvironmentSessionAggregateKey> = LinkedHashSet()

    override fun isSessionGroupComplete(key: SessionGroupAggregateKey): Boolean {
        if (affectedScopes.sessionGroupHotPaths[key] != HotPathEligibility.MonotonicUpdatedAtOnly) {
            return false
        }
        val complete = delegate.isSessionGroupComplete(key)
        if (complete) {
            approvedSessionGroupKeys.add(key)
        }
        return complete
    }

    override fun isEnvironmentComplete(key: EnvironmentSessionAggregateKey): Boolean {
        if (affectedScopes.environmentHotPaths[key.environmentId] != HotPathEligibility.MonotonicUpdatedAtOnly) {
            return false
        }
        val complete = delegate.isEnvironmentComplete(key)
        if (complete) {
            approvedEnvironmentKeys.add(key)
        }
        return complete
    }
}

private fun validateCutAndFoldedAlignment(
    owner: ProjectionOwner,
    range: AgentWatermarkRange,
    bounds: AgentWatermarkBounds,
    folded: FoldedPersonalChangeBatch,
): ProjectionResyncReason? {
    when (val continuity = verifyAgentWatermarkContinuity(previous = range.oldWatermark, bounds = bounds)) {
        is AgentWatermarkContinuityResult.ResyncRequired ->
            return ProjectionResyncReason.LaneDiscontinuity
        is AgentWatermarkContinuityResult.Continuous -> {
            if (continuity.current != range.newWatermark) {
                return ProjectionResyncReason.JournalCorruption
            }
        }
    }
    if (folded.owner != owner) {
        return ProjectionResyncReason.JournalCorruption
    }
    val affectedScopes = folded.affectedScopes
    if (!range.hasDurableChanges) {
        if (!folded.isEmpty || affectedScopes != FoldedAffectedScopes.Empty) {
            return ProjectionResyncReason.JournalCorruption
        }
        return null
    }
    if (folded.isEmpty) {
        return ProjectionResyncReason.JournalCorruption
    }
    if (!verifyFoldedEntriesWithinOwnerAndRange(owner, range, folded)) {
        return ProjectionResyncReason.JournalCorruption
    }
    if (!verifyFoldedScopesContainAllFoldedEndpoints(folded)) {
        return ProjectionResyncReason.JournalCorruption
    }
    return null
}

private fun verifyFoldedEntriesWithinOwnerAndRange(
    owner: ProjectionOwner,
    range: AgentWatermarkRange,
    folded: FoldedPersonalChangeBatch,
): Boolean {
    for ((rootId, removal) in folded.treeRemovals) {
        if (rootId != removal.rootAgentId ||
            removal.owner != owner ||
            !range.containsPosition(removal.lastPosition)
        ) {
            return false
        }
    }
    for ((agentId, change) in folded.agentChanges) {
        if (agentId != change.identity.agentId ||
            change.identity.owner != owner ||
            change.identity.rootAgentId in folded.treeRemovals ||
            !range.containsPosition(change.lastPosition)
        ) {
            return false
        }
    }
    for ((scheduleId, change) in folded.scheduleChanges) {
        if (scheduleId != change.identity.scheduleId ||
            change.identity.owner != owner ||
            change.identity.rootAgentId in folded.treeRemovals ||
            !range.containsPosition(change.lastPosition)
        ) {
            return false
        }
    }
    return true
}

private fun verifyFoldedScopesContainAllFoldedEndpoints(
    folded: FoldedPersonalChangeBatch,
): Boolean {
    val scopes = folded.affectedScopes
    for (envId in scopes.environmentHotPaths.keys) {
        if (envId.isBlank()) return false
    }
    for (envId in scopes.scheduleEnvironmentIds) {
        if (envId.isBlank()) return false
    }

    for (change in folded.agentChanges.values) {
        when (change) {
            is FoldedAgentChange.TurnBindingOnly -> Unit
            is FoldedAgentChange.Upsert -> {
                if (change.identity.isRoot) {
                    val afterRoot = change.durable.toRootIndexFactsOrNull() ?: return false
                    val beforeRoot = if (change.firstPreviousIndexFacts == null) {
                        null
                    } else {
                        change.firstPreviousIndexFacts as? RootIndexFacts ?: return false
                    }
                    if (afterRoot.tasksKey !in scopes.tasksKeys ||
                        afterRoot.sessionGroupKey !in scopes.sessionGroupHotPaths ||
                        afterRoot.cwd.environmentId !in scopes.environmentHotPaths
                    ) {
                        return false
                    }
                    if (beforeRoot != null) {
                        if (beforeRoot.tasksKey !in scopes.tasksKeys ||
                            beforeRoot.sessionGroupKey !in scopes.sessionGroupHotPaths ||
                            beforeRoot.cwd.environmentId !in scopes.environmentHotPaths
                        ) {
                            return false
                        }
                        if (affectsScheduleEnvironment(beforeRoot, afterRoot)) {
                            if (change.identity.agentId !in scopes.scheduleRootIds ||
                                beforeRoot.cwd.environmentId !in scopes.scheduleEnvironmentIds ||
                                afterRoot.cwd.environmentId !in scopes.scheduleEnvironmentIds
                            ) {
                                return false
                            }
                        }
                    } else if (afterRoot.lifecycleKind == SessionLifecycleKind.Scheduled) {
                        if (change.identity.agentId !in scopes.scheduleRootIds ||
                            afterRoot.cwd.environmentId !in scopes.scheduleEnvironmentIds
                        ) {
                            return false
                        }
                    }
                    if (!isMonotonicUpdatedAtStep(beforeRoot, afterRoot)) {
                        if (scopes.sessionGroupHotPaths[afterRoot.sessionGroupKey] !=
                            HotPathEligibility.RequiresAuthoritativeReplacement ||
                            scopes.environmentHotPaths[afterRoot.cwd.environmentId] !=
                            HotPathEligibility.RequiresAuthoritativeReplacement
                        ) {
                            return false
                        }
                        if (beforeRoot != null &&
                            (scopes.sessionGroupHotPaths[beforeRoot.sessionGroupKey] !=
                                HotPathEligibility.RequiresAuthoritativeReplacement ||
                                scopes.environmentHotPaths[beforeRoot.cwd.environmentId] !=
                                HotPathEligibility.RequiresAuthoritativeReplacement)
                        ) {
                            return false
                        }
                    }
                } else {
                    val parentId = change.identity.parentAgentId ?: return false
                    if (parentId !in scopes.subagentParentIds) return false
                }
            }
            is FoldedAgentChange.Removed -> {
                if (change.identity.isRoot) {
                    if (change.identity.agentId !in scopes.scheduleRootIds) return false
                    val beforeRoot = if (change.firstPreviousIndexFacts == null) {
                        null
                    } else {
                        change.firstPreviousIndexFacts as? RootIndexFacts ?: return false
                    }
                    if (beforeRoot != null) {
                        if (beforeRoot.tasksKey !in scopes.tasksKeys ||
                            scopes.sessionGroupHotPaths[beforeRoot.sessionGroupKey] !=
                            HotPathEligibility.RequiresAuthoritativeReplacement ||
                            scopes.environmentHotPaths[beforeRoot.cwd.environmentId] !=
                            HotPathEligibility.RequiresAuthoritativeReplacement ||
                            beforeRoot.cwd.environmentId !in scopes.scheduleEnvironmentIds
                        ) {
                            return false
                        }
                    } else if (scopes.tasksKeys.isEmpty() ||
                        scopes.sessionGroupHotPaths.isEmpty() ||
                        scopes.environmentHotPaths.isEmpty() ||
                        scopes.scheduleEnvironmentIds.isEmpty()
                    ) {
                        return false
                    }
                } else {
                    val parentId = change.identity.parentAgentId ?: return false
                    if (parentId !in scopes.subagentParentIds) return false
                }
            }
        }
    }

    for (removal in folded.treeRemovals.values) {
        if (removal.rootAgentId !in scopes.subagentParentIds ||
            removal.rootAgentId !in scopes.scheduleRootIds
        ) {
            return false
        }
        val beforeRoot = removal.firstPreviousRootIndexFacts
        if (beforeRoot != null) {
            if (beforeRoot.tasksKey !in scopes.tasksKeys ||
                scopes.sessionGroupHotPaths[beforeRoot.sessionGroupKey] !=
                HotPathEligibility.RequiresAuthoritativeReplacement ||
                scopes.environmentHotPaths[beforeRoot.cwd.environmentId] !=
                HotPathEligibility.RequiresAuthoritativeReplacement ||
                beforeRoot.cwd.environmentId !in scopes.scheduleEnvironmentIds
            ) {
                return false
            }
        } else if (scopes.tasksKeys.isEmpty() ||
            scopes.sessionGroupHotPaths.isEmpty() ||
            scopes.environmentHotPaths.isEmpty() ||
            scopes.scheduleEnvironmentIds.isEmpty()
        ) {
            return false
        }
    }

    for (change in folded.scheduleChanges.values) {
        if (change.identity.rootAgentId !in scopes.scheduleRootIds) return false
        val prev = when (change) {
            is FoldedScheduleChange.Upsert -> change.firstPreviousIndexFacts
            is FoldedScheduleChange.Removed -> change.firstPreviousIndexFacts
        }
        if (prev != null &&
            (prev.rootAgentId !in scopes.scheduleRootIds ||
                prev.environmentId !in scopes.scheduleEnvironmentIds)
        ) {
            return false
        }
    }

    return true
}

private fun affectsScheduleEnvironment(
    before: RootIndexFacts,
    after: RootIndexFacts,
): Boolean =
    before.cwd.environmentId != after.cwd.environmentId ||
        before.awaitingEvent != after.awaitingEvent ||
        before.hasError != after.hasError ||
        before.lifecycleKind != after.lifecycleKind

private fun hasCompleteReplacementsCoverage(
    affectedScopes: FoldedAffectedScopes,
    environmentFilters: Set<RootLifecycleFilter>,
    roots: RootDurableAggregateReplacements,
    children: ChildDurableAggregateReplacements,
    schedules: ScheduleDurableAggregateReplacements,
): Boolean {
    if (roots.tasksByKey.keys != affectedScopes.tasksKeys) {
        return false
    }

    val expectedSessionGroupKeys = affectedScopes.sessionGroupHotPaths.keys
    if (roots.sessionGroupsByKey.size + roots.monotonicSessionGroupKeys.size != expectedSessionGroupKeys.size) {
        return false
    }
    for (key in expectedSessionGroupKeys) {
        val inAuthoritative = key in roots.sessionGroupsByKey
        val inMonotonic = key in roots.monotonicSessionGroupKeys
        if (inAuthoritative == inMonotonic) return false
    }
    for (key in roots.monotonicSessionGroupKeys) {
        if (affectedScopes.sessionGroupHotPaths[key] != HotPathEligibility.MonotonicUpdatedAtOnly) {
            return false
        }
    }

    val expectedEnvKeys = LinkedHashSet<EnvironmentSessionAggregateKey>(
        affectedScopes.environmentHotPaths.size * environmentFilters.size,
    )
    for (envId in affectedScopes.environmentHotPaths.keys) {
        if (envId.isBlank()) return false
        for (filter in environmentFilters) {
            expectedEnvKeys.add(EnvironmentSessionAggregateKey(environmentId = envId, filter = filter))
        }
    }
    if (roots.environmentSessionsByKey.size + roots.monotonicEnvironmentKeys.size != expectedEnvKeys.size) {
        return false
    }
    for (key in expectedEnvKeys) {
        val inAuthoritative = key in roots.environmentSessionsByKey
        val inMonotonic = key in roots.monotonicEnvironmentKeys
        if (inAuthoritative == inMonotonic) return false
    }
    for (key in roots.monotonicEnvironmentKeys) {
        if (affectedScopes.environmentHotPaths[key.environmentId] != HotPathEligibility.MonotonicUpdatedAtOnly) {
            return false
        }
    }

    if (children.byParentAgentId.keys != affectedScopes.subagentParentIds) {
        return false
    }

    if (schedules.roots.keys != affectedScopes.scheduleRootIds) {
        return false
    }
    val expectedScheduleEnvs = LinkedHashSet<String>(
        affectedScopes.scheduleEnvironmentIds.size + schedules.roots.size,
    )
    expectedScheduleEnvs.addAll(affectedScopes.scheduleEnvironmentIds)
    for (replacement in schedules.roots.values) {
        val envId = replacement.rootState?.environmentId ?: continue
        expectedScheduleEnvs.add(envId)
    }
    if (schedules.environments.keys != expectedScheduleEnvs) {
        return false
    }

    return true
}

private fun verifyMonotonicOmissionsWereProven(
    roots: RootDurableAggregateReplacements,
    proof: GuardedMonotonicHotPathProof,
): Boolean {
    for (key in roots.monotonicSessionGroupKeys) {
        if (key !in proof.approvedSessionGroupKeys) return false
    }
    for (key in roots.monotonicEnvironmentKeys) {
        if (key !in proof.approvedEnvironmentKeys) return false
    }
    return true
}

private fun verifySnapshotConsistentWithFolded(
    folded: FoldedPersonalChangeBatch,
    children: ChildDurableAggregateReplacements,
    schedules: ScheduleDurableAggregateReplacements,
): Boolean {
    for (rootId in folded.treeRemovals.keys) {
        val childReplacement = children.byParentAgentId[rootId]
        if (childReplacement != ChildDurableParentReplacement.ParentRemoved) {
            return false
        }
        val scheduleReplacement = schedules.roots[rootId]
        if (scheduleReplacement !is ScheduleRootAggregateReplacement.Absent) {
            return false
        }
    }

    for ((agentId, change) in folded.agentChanges) {
        when (change) {
            is FoldedAgentChange.TurnBindingOnly -> {
                val childReplacement = children.byParentAgentId[agentId]
                if (childReplacement != null && childReplacement !is ChildDurableParentReplacement.Present) {
                    return false
                }
                if (change.identity.isRoot) {
                    val scheduleReplacement = schedules.roots[agentId]
                    if (scheduleReplacement is ScheduleRootAggregateReplacement.Absent) {
                        return false
                    }
                }
            }
            is FoldedAgentChange.Removed -> {
                val childReplacement = children.byParentAgentId[agentId]
                if (childReplacement != null && childReplacement != ChildDurableParentReplacement.ParentRemoved) {
                    return false
                }
                if (change.identity.isRoot) {
                    val scheduleReplacement = schedules.roots[agentId]
                    if (scheduleReplacement != null && scheduleReplacement !is ScheduleRootAggregateReplacement.Absent) {
                        return false
                    }
                }
            }
            is FoldedAgentChange.Upsert -> {
                val childReplacement = children.byParentAgentId[agentId]
                if (childReplacement != null) {
                    if (childReplacement !is ChildDurableParentReplacement.Present ||
                        childReplacement.aggregate.childCount != change.durable.childCount
                    ) {
                        return false
                    }
                }
                if (change.identity.isRoot) {
                    val scheduleReplacement = schedules.roots[agentId]
                    if (scheduleReplacement != null) {
                        val rootState = scheduleReplacement.rootState ?: return false
                        val afterRoot = change.durable.toRootIndexFactsOrNull() ?: return false
                        if (rootState.rootAgentId != agentId ||
                            rootState.environmentId != afterRoot.cwd.environmentId ||
                            rootState.lifecycleKind != afterRoot.lifecycleKind ||
                            rootState.durableVersion != change.durable.durableVersion ||
                            rootState.durablePhase != change.durable.durablePhase ||
                            rootState.hasPendingAsk != change.durable.hasPendingAsk ||
                            rootState.updatedAt != change.durable.updatedAt
                        ) {
                            return false
                        }
                    }
                }
            }
        }
    }

    for (change in folded.scheduleChanges.values) {
        if (change is FoldedScheduleChange.Upsert) {
            val scheduleReplacement = schedules.roots[change.identity.rootAgentId]
            if (scheduleReplacement !is ScheduleRootAggregateReplacement.Scheduled) {
                return false
            }
        }
    }

    return true
}
