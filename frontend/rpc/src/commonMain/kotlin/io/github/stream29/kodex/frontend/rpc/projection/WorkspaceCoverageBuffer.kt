package io.github.stream29.kodex.frontend.rpc.projection

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentLanePosition
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrier
import io.github.stream29.kodex.app.sessioncatalog.contract.DeletionBarrierTarget
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSortKey
import io.github.stream29.kodex.app.sessioncatalog.contract.InFlightPageRead
import io.github.stream29.kodex.app.sessioncatalog.contract.LocalMutationEpoch
import io.github.stream29.kodex.app.sessioncatalog.contract.ObservationCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadAuthorityDecision
import io.github.stream29.kodex.app.sessioncatalog.contract.PageReadInvalidationReason
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryCoverage
import io.github.stream29.kodex.app.sessioncatalog.contract.PersonalQueryKey
import io.github.stream29.kodex.app.sessioncatalog.contract.PrefixUpdateOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPageInfo
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryPrefixEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.QuerySegmentBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.QueryWorkspaceCutState
import io.github.stream29.kodex.app.sessioncatalog.contract.applyDurableMembershipUpdate
import io.github.stream29.kodex.app.sessioncatalog.contract.evaluateInFlightPageRead
import io.github.stream29.kodex.app.sessioncatalog.contract.invalidateInFlightPageReadOrNull

/** Default per-read ceiling for buffered partition mutations during concurrent pagination (§5.5 step 4). */
internal const val DefaultMaxBufferedPageMutations: Int = ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION * 2

/**
 * One partition-scoped durable mutation recorded while an in-flight page read `R` is pending (§5.5).
 * Replayed after `Hq` strictly when [lastPosition] lies after `Hq[lane]` (§5.3 step 4).
 */
internal data class BufferedPartitionMutation<ID, K>(
    val id: ID,
    val newSortKeyOrNull: K?,
    val matchesPartition: Boolean,
    val lastPosition: AgentLanePosition,
) where K : DurableSortKey, K : Comparable<K>

/**
 * Bounded immutable buffer accumulating partition-wide durable mutations for an in-flight read `R` (§5.5).
 * Exceeding [maxMutations] sets [continuous] to `false`, causing `evaluateInFlightPageAuthority` to
 * revoke `R` with [PageReadInvalidationReason.BufferIncomplete] instead of silently dropping deltas.
 */
internal data class InFlightPageDeltaBuffer<ID, K>(
    val mutations: List<BufferedPartitionMutation<ID, K>> = emptyList(),
    val continuous: Boolean = true,
    val maxMutations: Int = DefaultMaxBufferedPageMutations,
) where K : DurableSortKey, K : Comparable<K> {
    init {
        require(maxMutations > 0) {
            "InFlightPageDeltaBuffer.maxMutations must be positive (got $maxMutations)."
        }
    }

    fun append(mutation: BufferedPartitionMutation<ID, K>): InFlightPageDeltaBuffer<ID, K> {
        if (!continuous) return this
        if (mutations.size >= maxMutations) {
            return copy(mutations = emptyList(), continuous = false)
        }
        return copy(mutations = mutations + mutation)
    }

    fun markDiscontinuous(): InFlightPageDeltaBuffer<ID, K> =
        if (!continuous && mutations.isEmpty()) this else copy(mutations = emptyList(), continuous = false)
}

/**
 * Bounded staged reply held while `PageReadAuthorityDecision.DeferUntilCovered` waits for the
 * workspace personal watermark `H_agent` to cover [pageCut] (`Hq`, §5.3 step 3, §5.5).
 */
internal data class DeferredPageReply<ID, K>(
    val read: InFlightPageRead<ID, K>,
    val incomingEntries: List<QueryPrefixEntry<ID, K>>,
    val nextPageInfo: QueryPageInfo<K>,
    val pageCut: AgentWatermark,
    val deltaBuffer: InFlightPageDeltaBuffer<ID, K> = InFlightPageDeltaBuffer(),
) where K : DurableSortKey, K : Comparable<K>

/**
 * Pure outcome of merging a verified page into a [PersonalQueryCoverage] (§5.4, §5.6).
 *
 * When merging exceeds `coverage.maxEntries` (default [ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION] = 800),
 * advances via [PersonalQueryCoverage.nextSegmentBoundsOrNull], releasing the previous segment's entries
 * in [releasedEntries] and retaining the bounded segment transition marker in [nextSegmentBounds].
 */
internal data class PageMergeOutcome<ID, K>(
    val coverage: PersonalQueryCoverage<ID, K>,
    val nextSegmentBounds: QuerySegmentBounds<K>? = null,
    val segmentAdvanced: Boolean = false,
    val previousSegmentCoverage: PersonalQueryCoverage<ID, K>? = null,
    val releasedEntries: List<QueryPrefixEntry<ID, K>> = emptyList(),
) where K : DurableSortKey, K : Comparable<K>

/**
 * Retention priority hint for one personal catalog query partition during workspace budget enforcement (§5.6).
 * Eviction order: closed/invisible partitions first, then LRU non-foreground partitions, then remaining.
 */
internal data class CatalogPartitionRetention(
    val visible: Boolean = true,
    val foreground: Boolean = false,
    val lastUsedOrder: Long = 0L,
)

/** Pure result of enforcing the workspace-wide cold catalog entity budget (§5.6). */
internal data class WorkspaceCatalogBudgetResult(
    val coverages: Map<PersonalQueryKey, PersonalQueryCoverage<AgentId, *>>,
    val trimmedPartitions: Set<PersonalQueryKey>,
    val releasedPartitions: Set<PersonalQueryKey>,
    val evictedCatalogAgentIds: Set<AgentId>,
    val revokedInFlightReads: Map<PersonalQueryKey, PageReadInvalidationReason>,
    val remainingUnprotectedAgentCount: Int,
)

/**
 * Pure functional pagination coverage, segment-boundary, concurrent page-buffer, and budget
 * enforcement engine (§5.3–§5.6, §6.4).
 *
 * Performs zero I/O, holds zero mutable state, and reuses all frozen contract types and rules
 * from `ProjectionCoverage.kt` and `ProjectionCut.kt`.
 */
internal object WorkspaceCoverageBuffer {

    /**
     * Evaluates delivery authority for an in-flight personal page read [read] against workspace
     * watermark [currentWatermark], [currentBindingToken], active [deletionBarriers], and
     * [localMutationEpoch] (§5.3, §5.5, §6.4).
     *
     * Returns:
     * - [PageReadAuthorityDecision.ReadyToApply] when authority is intact and `H >= Hq`;
     * - [PageReadAuthorityDecision.DeferUntilCovered] when authority is intact but `Hq` is ahead of `H`;
     * - [PageReadAuthorityDecision.Revoked] when binding, segment, anchor, stream cursor, deletion
     *   barrier, local mutation epoch, buffer continuity, or minimum watermark invalidated the read.
     */
    fun <ID, K> evaluateInFlightPageAuthority(
        read: InFlightPageRead<ID, K>,
        currentWatermark: AgentWatermark,
        currentBindingToken: Long,
        deletionBarriers: Collection<DeletionBarrier>,
        localMutationEpoch: LocalMutationEpoch,
        pageCut: AgentWatermark = read.registration.minWatermark,
        currentCursor: ObservationCursor = read.registration.startCursor,
        currentQueryKey: PersonalQueryKey = read.queryKey,
        currentSegment: QuerySegmentBounds<K> = read.segment,
        currentTailEntry: QueryPrefixEntry<ID, K>? = read.anchorEntryOrNull(),
        bufferContinuous: Boolean = true,
        partitionEvicted: Boolean = false,
    ): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> {
        val workspace = QueryWorkspaceCutState(
            workspaceWatermark = currentWatermark,
            currentCursor = currentCursor,
            currentBindingToken = currentBindingToken,
            currentMutationEpoch = localMutationEpoch,
            bufferContinuous = bufferContinuous,
        )
        invalidateInFlightPageReadOrNull(
            read = read,
            currentQueryKey = currentQueryKey,
            currentSegment = currentSegment,
            currentTailEntry = currentTailEntry,
            workspace = workspace,
            partitionEvicted = partitionEvicted,
        )?.let { reason ->
            return PageReadAuthorityDecision.Revoked(reason)
        }
        deletionBarrierInvalidationOrNull(
            read = read,
            deletionBarriers = deletionBarriers,
        )?.let { reason ->
            return PageReadAuthorityDecision.Revoked(reason)
        }
        return evaluateInFlightPageRead(
            read = read,
            replyCut = pageCut,
            currentQueryKey = currentQueryKey,
            currentSegment = currentSegment,
            currentTailEntry = currentTailEntry,
            workspace = workspace,
            partitionEvicted = partitionEvicted,
        )
    }

    /** Re-evaluates a previously staged [DeferredPageReply] once workspace `H_agent` advances (§5.3 step 3, §5.5). */
    fun <ID, K> evaluateDeferredPageReply(
        deferred: DeferredPageReply<ID, K>,
        currentWatermark: AgentWatermark,
        currentBindingToken: Long,
        deletionBarriers: Collection<DeletionBarrier>,
        localMutationEpoch: LocalMutationEpoch,
        currentCursor: ObservationCursor = deferred.read.registration.startCursor,
        currentQueryKey: PersonalQueryKey = deferred.read.queryKey,
        currentSegment: QuerySegmentBounds<K> = deferred.read.segment,
        currentTailEntry: QueryPrefixEntry<ID, K>? = deferred.read.anchorEntryOrNull(),
        partitionEvicted: Boolean = false,
    ): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> =
        evaluateInFlightPageAuthority(
            read = deferred.read,
            currentWatermark = currentWatermark,
            currentBindingToken = currentBindingToken,
            deletionBarriers = deletionBarriers,
            localMutationEpoch = localMutationEpoch,
            pageCut = deferred.pageCut,
            currentCursor = currentCursor,
            currentQueryKey = currentQueryKey,
            currentSegment = currentSegment,
            currentTailEntry = currentTailEntry,
            bufferContinuous = deferred.deltaBuffer.continuous,
            partitionEvicted = partitionEvicted,
        )

    /**
     * Merges a verified page ([incomingEntries], [nextPageInfo], [pageCut]) into [coverage],
     * maintaining a strictly ordered deduplicated contiguous prefix and advancing to
     * [PersonalQueryCoverage.nextSegmentBoundsOrNull] whenever the merged size exceeds
     * `coverage.maxEntries` (default [ProjectionCoverageBudgets.MAX_IDS_PER_PARTITION] = 800, §5.4, §5.6).
     */
    fun <ID, K> mergePageIntoCoverage(
        coverage: PersonalQueryCoverage<ID, K>,
        incomingEntries: List<QueryPrefixEntry<ID, K>>,
        nextPageInfo: QueryPageInfo<K>,
        pageCut: AgentWatermark,
        replaceExistingPrefix: Boolean = false,
    ): PageMergeOutcome<ID, K> where K : DurableSortKey, K : Comparable<K> {
        val mergedCut = coverage.cut.join(pageCut)
        val startExclusive = coverage.segment.segmentStartExclusive
        val mergedById = LinkedHashMap<ID, QueryPrefixEntry<ID, K>>(
            (if (replaceExistingPrefix) 0 else coverage.entries.size) + incomingEntries.size,
        )

        if (!replaceExistingPrefix) {
            for (existing in coverage.entries) {
                if (startExclusive == null || existing.sortKey > startExclusive) {
                    mergedById[existing.id] = existing
                }
            }
        }
        for (incoming in incomingEntries) {
            if (startExclusive == null || incoming.sortKey > startExclusive) {
                mergedById[incoming.id] = incoming
            }
        }

        val sortedMerged = mergedById.values.sortedBy { it.sortKey }
        for (index in 1 until sortedMerged.size) {
            require(sortedMerged[index - 1].sortKey < sortedMerged[index].sortKey) {
                "Frozen total order violated during page merge: distinct ids " +
                    "${sortedMerged[index - 1].id} and ${sortedMerged[index].id} share sortKey ${sortedMerged[index].sortKey}."
            }
        }

        if (sortedMerged.size <= coverage.maxEntries) {
            val updatedCoverage = coverage.copy(
                entries = sortedMerged,
                pageInfo = nextPageInfo.copy(
                    hasMore = nextPageInfo.hasMore,
                    tailKeyInclusive = sortedMerged.lastOrNull()?.sortKey,
                ),
                cut = mergedCut,
                inFlightRead = null,
            )
            val candidateNextSegment = if (updatedCoverage.isAtSegmentCapacity) {
                updatedCoverage.nextSegmentBoundsOrNull()
            } else {
                null
            }
            return PageMergeOutcome(
                coverage = updatedCoverage,
                nextSegmentBounds = candidateNextSegment,
                segmentAdvanced = false,
                previousSegmentCoverage = null,
                releasedEntries = emptyList(),
            )
        }

        val cappedPrefix = sortedMerged.subList(0, coverage.maxEntries).toList()
        val overflow = sortedMerged.subList(coverage.maxEntries, sortedMerged.size).toList()
        val cappedCurrentSegment = coverage.copy(
            entries = cappedPrefix,
            pageInfo = nextPageInfo.copy(
                hasMore = true,
                tailKeyInclusive = cappedPrefix.last().sortKey,
            ),
            cut = mergedCut,
            inFlightRead = null,
        )

        val nextSegment = cappedCurrentSegment.nextSegmentBoundsOrNull()
            ?: return PageMergeOutcome(
                coverage = cappedCurrentSegment,
                nextSegmentBounds = null,
                segmentAdvanced = false,
                previousSegmentCoverage = null,
                releasedEntries = overflow,
            )

        val nextSegmentEntries: List<QueryPrefixEntry<ID, K>>
        val extraDropped: List<QueryPrefixEntry<ID, K>>
        val nextSegmentHasMore: Boolean
        if (overflow.size > coverage.maxEntries) {
            nextSegmentEntries = overflow.subList(0, coverage.maxEntries).toList()
            extraDropped = overflow.subList(coverage.maxEntries, overflow.size).toList()
            nextSegmentHasMore = true
        } else {
            nextSegmentEntries = overflow
            extraDropped = emptyList()
            nextSegmentHasMore = nextPageInfo.hasMore
        }

        val advancedCoverage = PersonalQueryCoverage(
            queryKey = coverage.queryKey,
            segment = nextSegment,
            entries = nextSegmentEntries,
            pageInfo = nextPageInfo.copy(
                hasMore = nextSegmentHasMore,
                tailKeyInclusive = nextSegmentEntries.lastOrNull()?.sortKey,
            ),
            cut = mergedCut,
            bindingToken = coverage.bindingToken,
            maxEntries = coverage.maxEntries,
            inFlightRead = null,
        )

        val released = if (extraDropped.isEmpty()) {
            cappedPrefix
        } else {
            ArrayList<QueryPrefixEntry<ID, K>>(cappedPrefix.size + extraDropped.size).apply {
                addAll(cappedPrefix)
                addAll(extraDropped)
            }
        }

        return PageMergeOutcome(
            coverage = advancedCoverage,
            nextSegmentBounds = nextSegment,
            segmentAdvanced = true,
            previousSegmentCoverage = cappedCurrentSegment,
            releasedEntries = released,
        )
    }

    /**
     * Explicitly advances a full-capacity [coverage] to its frozen next segment bounds, releasing
     * the previous segment's entries while preserving keyset continuity (§5.4, §5.6).
     * Returns `null` when no next segment is available (`!hasMore`, empty tail, or max index).
     */
    fun <ID, K> advanceCoverageToNextSegmentOrNull(
        coverage: PersonalQueryCoverage<ID, K>,
    ): PageMergeOutcome<ID, K>? where K : DurableSortKey, K : Comparable<K> {
        val nextSegment = coverage.nextSegmentBoundsOrNull() ?: return null
        val advanced = PersonalQueryCoverage<ID, K>(
            queryKey = coverage.queryKey,
            segment = nextSegment,
            entries = emptyList(),
            pageInfo = coverage.pageInfo.copy(
                hasMore = true,
                tailKeyInclusive = null,
            ),
            cut = coverage.cut,
            bindingToken = coverage.bindingToken,
            maxEntries = coverage.maxEntries,
            inFlightRead = null,
        )
        return PageMergeOutcome(
            coverage = advanced,
            nextSegmentBounds = nextSegment,
            segmentAdvanced = true,
            previousSegmentCoverage = coverage,
            releasedEntries = coverage.entries,
        )
    }

    /**
     * Replays buffered post-`pageCut` durable mutations (`lastPosition > pageCut[lane]`) onto a
     * merged coverage in arrival order (§5.3 step 4, §5.5 step 3).
     */
    fun <ID, K> replayBufferedMutationsAfterCut(
        coverage: PersonalQueryCoverage<ID, K>,
        buffer: InFlightPageDeltaBuffer<ID, K>,
        pageCut: AgentWatermark,
    ): PersonalQueryCoverage<ID, K> where K : DurableSortKey, K : Comparable<K> {
        var current = coverage
        for (mutation in buffer.mutations) {
            if (!mutation.lastPosition.isAfter(pageCut)) continue
            current = applyEntityMutationToCoverage(
                coverage = current,
                id = mutation.id,
                newSortKeyOrNull = mutation.newSortKeyOrNull,
                matchesPartition = mutation.matchesPartition,
            ).coverage
        }
        return current
    }

    /**
     * Locally updates [coverage] when an entity changes name, cwd, bucket, timestamp, or is
     * deleted (§5.4, §5.5 step 2):
     * - If `!matchesPartition` or `newSortKeyOrNull == null`, removes [id] while preserving a contiguous prefix.
     * - If [id] belongs inside the covered range, inserts/reorders in frozen total order, evicting
     *   tail overflow past `maxEntries`, shrinking `tailKeyInclusive`, and setting `hasMore = true`.
     * - If [id] moves past the known tail while `hasMore` is true (or before `segmentStartExclusive`),
     *   removes [id] without guessing unknown rank.
     * - Any mutation breaking an active continuation anchor immediately revokes `inFlightRead`.
     */
    fun <ID, K> applyEntityMutationToCoverage(
        coverage: PersonalQueryCoverage<ID, K>,
        id: ID,
        newSortKeyOrNull: K?,
        matchesPartition: Boolean,
    ): PrefixUpdateOutcome<ID, K> where K : DurableSortKey, K : Comparable<K> {
        val effectiveSortKey = if (matchesPartition) newSortKeyOrNull else null
        return coverage.applyDurableMembershipUpdate(
            id = id,
            newSortKey = effectiveSortKey,
        )
    }

    /**
     * Enforces the workspace-wide distinct cold catalog agent budget
     * ([ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS] = 2048, §5.6).
     *
     * Trims strictly from the tail of cold/unprotected query prefixes in eviction priority order
     * (closed/invisible first, then LRU non-foreground, then remaining), contracting
     * `tailKeyInclusive`, setting `hasMore = true`, and revoking affected in-flight reads with
     * [PageReadInvalidationReason.BudgetEvicted]. Never evicts any ID in [protectedAgentIds]
     * (Tabs, ActiveSet, or required parents/roots).
     */
    fun enforceWorkspaceCatalogBudget(
        coverages: Map<PersonalQueryKey, PersonalQueryCoverage<AgentId, *>>,
        protectedAgentIds: Set<AgentId>,
        maxCatalogAgents: Int = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
        partitionRetention: Map<PersonalQueryKey, CatalogPartitionRetention> = emptyMap(),
    ): WorkspaceCatalogBudgetResult {
        require(maxCatalogAgents >= 0) {
            "maxCatalogAgents must be non-negative (got $maxCatalogAgents)."
        }
        if (coverages.isEmpty()) {
            return WorkspaceCatalogBudgetResult(
                coverages = emptyMap(),
                trimmedPartitions = emptySet(),
                releasedPartitions = emptySet(),
                evictedCatalogAgentIds = emptySet(),
                revokedInFlightReads = emptyMap(),
                remainingUnprotectedAgentCount = 0,
            )
        }

        // Count references per unprotected catalog agent across all coverages.
        val unprotectedRefCounts = HashMap<AgentId, Int>()
        for (coverage in coverages.values) {
            for (entry in coverage.entries) {
                if (entry.id !in protectedAgentIds) {
                    unprotectedRefCounts[entry.id] = (unprotectedRefCounts[entry.id] ?: 0) + 1
                }
            }
        }

        if (unprotectedRefCounts.size <= maxCatalogAgents) {
            return WorkspaceCatalogBudgetResult(
                coverages = LinkedHashMap(coverages),
                trimmedPartitions = emptySet(),
                releasedPartitions = emptySet(),
                evictedCatalogAgentIds = emptySet(),
                revokedInFlightReads = emptyMap(),
                remainingUnprotectedAgentCount = unprotectedRefCounts.size,
            )
        }

        val orderedKeys = coverages.keys.withIndex()
            .sortedWith(
                compareBy<IndexedValue<PersonalQueryKey>>(
                    { indexEntry ->
                        val retention = partitionRetention[indexEntry.value]
                        when {
                            retention == null -> 1
                            !retention.visible -> 0
                            !retention.foreground -> 1
                            else -> 2
                        }
                    },
                    { indexEntry -> partitionRetention[indexEntry.value]?.lastUsedOrder ?: 0L },
                    { indexEntry -> indexEntry.index },
                ),
            )
            .map { it.value }

        val updatedCoverages = LinkedHashMap<PersonalQueryKey, PersonalQueryCoverage<AgentId, *>>(coverages)
        val trimmedPartitions = LinkedHashSet<PersonalQueryKey>()
        val releasedPartitions = LinkedHashSet<PersonalQueryKey>()
        val evictedCatalogAgentIds = LinkedHashSet<AgentId>()
        val revokedInFlightReads = LinkedHashMap<PersonalQueryKey, PageReadInvalidationReason>()

        for (key in orderedKeys) {
            if (unprotectedRefCounts.size <= maxCatalogAgents) break
            val coverage = updatedCoverages[key] ?: continue
            if (coverage.entries.isEmpty()) continue

            val retention = partitionRetention[key]
            val releaseWhenEmpty = retention != null && !retention.visible
            val trimResult = trimUnprotectedTail(
                coverage = coverage,
                protectedAgentIds = protectedAgentIds,
                unprotectedRefCounts = unprotectedRefCounts,
                maxCatalogAgents = maxCatalogAgents,
                evictedCatalogAgentIds = evictedCatalogAgentIds,
            )

            if (!trimResult.trimmed) continue
            trimmedPartitions.add(key)
            if (trimResult.inFlightReadRevoked) {
                revokedInFlightReads[key] = PageReadInvalidationReason.BudgetEvicted
            }
            if (releaseWhenEmpty && trimResult.coverage.entries.isEmpty()) {
                updatedCoverages.remove(key)
                releasedPartitions.add(key)
            } else {
                updatedCoverages[key] = trimResult.coverage
            }
        }

        return WorkspaceCatalogBudgetResult(
            coverages = updatedCoverages,
            trimmedPartitions = trimmedPartitions,
            releasedPartitions = releasedPartitions,
            evictedCatalogAgentIds = evictedCatalogAgentIds,
            revokedInFlightReads = revokedInFlightReads,
            remainingUnprotectedAgentCount = unprotectedRefCounts.size,
        )
    }
}

internal fun <ID, K> evaluateInFlightPageAuthority(
    read: InFlightPageRead<ID, K>,
    currentWatermark: AgentWatermark,
    currentBindingToken: Long,
    deletionBarriers: Collection<DeletionBarrier>,
    localMutationEpoch: LocalMutationEpoch,
    pageCut: AgentWatermark = read.registration.minWatermark,
    currentCursor: ObservationCursor = read.registration.startCursor,
    currentQueryKey: PersonalQueryKey = read.queryKey,
    currentSegment: QuerySegmentBounds<K> = read.segment,
    currentTailEntry: QueryPrefixEntry<ID, K>? = read.anchorEntryOrNull(),
    bufferContinuous: Boolean = true,
    partitionEvicted: Boolean = false,
): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> =
    WorkspaceCoverageBuffer.evaluateInFlightPageAuthority(
        read = read,
        currentWatermark = currentWatermark,
        currentBindingToken = currentBindingToken,
        deletionBarriers = deletionBarriers,
        localMutationEpoch = localMutationEpoch,
        pageCut = pageCut,
        currentCursor = currentCursor,
        currentQueryKey = currentQueryKey,
        currentSegment = currentSegment,
        currentTailEntry = currentTailEntry,
        bufferContinuous = bufferContinuous,
        partitionEvicted = partitionEvicted,
    )

internal fun <ID, K> evaluateDeferredPageReply(
    deferred: DeferredPageReply<ID, K>,
    currentWatermark: AgentWatermark,
    currentBindingToken: Long,
    deletionBarriers: Collection<DeletionBarrier>,
    localMutationEpoch: LocalMutationEpoch,
    currentCursor: ObservationCursor = deferred.read.registration.startCursor,
    currentQueryKey: PersonalQueryKey = deferred.read.queryKey,
    currentSegment: QuerySegmentBounds<K> = deferred.read.segment,
    currentTailEntry: QueryPrefixEntry<ID, K>? = deferred.read.anchorEntryOrNull(),
    partitionEvicted: Boolean = false,
): PageReadAuthorityDecision where K : DurableSortKey, K : Comparable<K> =
    WorkspaceCoverageBuffer.evaluateDeferredPageReply(
        deferred = deferred,
        currentWatermark = currentWatermark,
        currentBindingToken = currentBindingToken,
        deletionBarriers = deletionBarriers,
        localMutationEpoch = localMutationEpoch,
        currentCursor = currentCursor,
        currentQueryKey = currentQueryKey,
        currentSegment = currentSegment,
        currentTailEntry = currentTailEntry,
        partitionEvicted = partitionEvicted,
    )

internal fun <ID, K> mergePageIntoCoverage(
    coverage: PersonalQueryCoverage<ID, K>,
    incomingEntries: List<QueryPrefixEntry<ID, K>>,
    nextPageInfo: QueryPageInfo<K>,
    pageCut: AgentWatermark,
    replaceExistingPrefix: Boolean = false,
): PageMergeOutcome<ID, K> where K : DurableSortKey, K : Comparable<K> =
    WorkspaceCoverageBuffer.mergePageIntoCoverage(
        coverage = coverage,
        incomingEntries = incomingEntries,
        nextPageInfo = nextPageInfo,
        pageCut = pageCut,
        replaceExistingPrefix = replaceExistingPrefix,
    )

internal fun <ID, K> applyEntityMutationToCoverage(
    coverage: PersonalQueryCoverage<ID, K>,
    id: ID,
    newSortKeyOrNull: K?,
    matchesPartition: Boolean,
): PrefixUpdateOutcome<ID, K> where K : DurableSortKey, K : Comparable<K> =
    WorkspaceCoverageBuffer.applyEntityMutationToCoverage(
        coverage = coverage,
        id = id,
        newSortKeyOrNull = newSortKeyOrNull,
        matchesPartition = matchesPartition,
    )

internal fun enforceWorkspaceCatalogBudget(
    coverages: Map<PersonalQueryKey, PersonalQueryCoverage<AgentId, *>>,
    protectedAgentIds: Set<AgentId>,
    maxCatalogAgents: Int = ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS,
    partitionRetention: Map<PersonalQueryKey, CatalogPartitionRetention> = emptyMap(),
): WorkspaceCatalogBudgetResult = WorkspaceCoverageBuffer.enforceWorkspaceCatalogBudget(
    coverages = coverages,
    protectedAgentIds = protectedAgentIds,
    maxCatalogAgents = maxCatalogAgents,
    partitionRetention = partitionRetention,
)

private data class TrimmedAgentCoverage(
    val coverage: PersonalQueryCoverage<AgentId, *>,
    val trimmed: Boolean,
    val inFlightReadRevoked: Boolean,
)

private fun <K> trimUnprotectedTail(
    coverage: PersonalQueryCoverage<AgentId, K>,
    protectedAgentIds: Set<AgentId>,
    unprotectedRefCounts: MutableMap<AgentId, Int>,
    maxCatalogAgents: Int,
    evictedCatalogAgentIds: MutableSet<AgentId>,
): TrimmedAgentCoverage where K : DurableSortKey, K : Comparable<K> {
    val entries = coverage.entries
    var unprotectedRemainingInPartition = entries.count { it.id !in protectedAgentIds }
    if (unprotectedRemainingInPartition == 0) {
        return TrimmedAgentCoverage(
            coverage = coverage,
            trimmed = false,
            inFlightReadRevoked = false,
        )
    }

    var keepSize = entries.size
    while (keepSize > 0 && unprotectedRefCounts.size > maxCatalogAgents && unprotectedRemainingInPartition > 0) {
        val removed = entries[keepSize - 1]
        keepSize -= 1
        if (removed.id !in protectedAgentIds) {
            unprotectedRemainingInPartition -= 1
            val currentCount = unprotectedRefCounts[removed.id]
            if (currentCount != null) {
                if (currentCount <= 1) {
                    unprotectedRefCounts.remove(removed.id)
                    evictedCatalogAgentIds.add(removed.id)
                } else {
                    unprotectedRefCounts[removed.id] = currentCount - 1
                }
            }
        }
    }

    if (keepSize == entries.size) {
        return TrimmedAgentCoverage(
            coverage = coverage,
            trimmed = false,
            inFlightReadRevoked = false,
        )
    }

    val nextEntries = if (keepSize == 0) emptyList() else entries.subList(0, keepSize).toList()
    val hadInFlight = coverage.inFlightRead != null
    val updated = coverage.copy(
        entries = nextEntries,
        pageInfo = coverage.pageInfo.copy(
            hasMore = true,
            tailKeyInclusive = nextEntries.lastOrNull()?.sortKey,
        ),
        inFlightRead = null,
    )
    return TrimmedAgentCoverage(
        coverage = updated,
        trimmed = true,
        inFlightReadRevoked = hadInFlight,
    )
}

private fun <ID, K> InFlightPageRead<ID, K>.anchorEntryOrNull(): QueryPrefixEntry<ID, K>?
    where K : DurableSortKey, K : Comparable<K> {
    val id = anchorId
    val sortKey = anchorSortKey
    return if (id != null && sortKey != null) {
        QueryPrefixEntry(id = id, sortKey = sortKey)
    } else {
        null
    }
}

private fun <ID, K> deletionBarrierInvalidationOrNull(
    read: InFlightPageRead<ID, K>,
    deletionBarriers: Collection<DeletionBarrier>,
): PageReadInvalidationReason? where K : DurableSortKey, K : Comparable<K> {
    if (deletionBarriers.isEmpty()) return null

    // Any deletion barrier committed after this read was registered invalidates pre-deletion delivery (§6.4).
    for (barrier in deletionBarriers) {
        if (barrier.localMutationEpoch > read.registration.localMutationEpoch) {
            return PageReadInvalidationReason.LocalMutationEpochAdvanced
        }
    }

    // Revoke if the query scope itself targets an agent/tree covered by an active deletion barrier.
    when (val key = read.queryKey) {
        is PersonalQueryKey.SubagentsHistory -> {
            if (deletionBarriers.any { it.target.matchesAgentIdDirectlyOrAsRoot(key.parentAgentId) }) {
                return PageReadInvalidationReason.BindingOrKeyChanged
            }
        }
        is PersonalQueryKey.Schedules -> {
            val rootId = key.rootAgentId
            if (rootId != null && deletionBarriers.any { it.target.matchesAgentIdDirectlyOrAsRoot(rootId) }) {
                return PageReadInvalidationReason.BindingOrKeyChanged
            }
        }
        is PersonalQueryKey.TasksPartition,
        is PersonalQueryKey.SessionGroups,
        is PersonalQueryKey.SessionGroupPage,
        -> Unit
    }

    // Revoke continuation read if its AgentId anchor is covered by an active deletion barrier (§5.5 step 2).
    val anchor = read.anchorId
    if (anchor is AgentId && deletionBarriers.any { it.target.matchesAgentIdDirectlyOrAsRoot(anchor) }) {
        return PageReadInvalidationReason.AnchorInvalidated
    }

    return null
}

private fun DeletionBarrierTarget.matchesAgentIdDirectlyOrAsRoot(agentId: AgentId): Boolean = when (this) {
    is DeletionBarrierTarget.Agent -> this.agentId == agentId
    is DeletionBarrierTarget.Tree -> this.rootAgentId == agentId
}
