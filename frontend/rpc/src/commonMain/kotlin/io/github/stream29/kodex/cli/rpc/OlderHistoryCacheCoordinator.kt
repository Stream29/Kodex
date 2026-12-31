package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.rpc.cache.CachedHistoryWorkGroupSummary
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheBudget
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheEpochToken
import io.github.stream29.kodex.frontend.rpc.cache.HistorySummaryCachePort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Duration
import kotlin.time.Instant

private const val MaxPendingOlderTickets: Int = 4
private val OlderCacheLogger = KotlinLogging.logger {}

/**
 * Per-binding coordinator implementing Stage 3 (S5) main History `WindowQuery.Older` cache
 * consumption, strict restoration, single authorized cold recovery on bad cache, expansion
 * contradiction revocation, and one-shot post-accept writeback tickets.
 *
 * Holds no second history cache and retains no message/tool bodies beyond the transient identity
 * match of an in-flight `loadOlder` result until settlement or teardown.
 */
internal class OlderHistoryCacheCoordinator(
    private val agentId: AgentId,
    private val historyCache: HistorySummaryCachePort,
    private val ensurePageActive: () -> Unit,
    private val isAuthorizedAndActive: () -> Boolean,
    private val currentHead: () -> TimelineHead,
    private val checkGeneration: (TimelineHead) -> Unit,
    private val acceptWindowHead: (TimelineHead) -> Unit,
) {
    private data class ReusedGroupKey(
        val revertClock: RevertClock,
        val positionRange: PositionSpan,
    )

    private data class AcceptedReusedGroup(
        val revertClock: RevertClock,
        val anchorPosition: HistoryPosition,
        val positionRange: PositionSpan,
        val itemCount: Int,
        val progressNoteCount: Int,
    )

    private class PendingOlderTicket(
        val resultRef: AgentHistoryResult,
        val revertClock: RevertClock,
        val epochToken: ClientCacheEpochToken,
        val reusedGroups: List<AcceptedReusedGroup>,
        val computedSummaries: List<CachedHistoryWorkGroupSummary>,
    )

    private sealed interface RestorationOutcome {
        data class Restored(
            val window: WindowView,
            val reusedAnchors: Set<HistoryPosition>,
            val reusedGroups: List<AcceptedReusedGroup>,
        ) : RestorationOutcome

        data class Inconsistent(
            val reason: String,
            val offendingAnchors: List<HistoryPosition>,
        ) : RestorationOutcome
    }

    private val pendingTickets = MutableStateFlow<List<PendingOlderTicket>>(emptyList())
    private val acceptedReusedGroups = MutableStateFlow<Map<ReusedGroupKey, AcceptedReusedGroup>>(emptyMap())

    suspend fun readOlder(
        older: WindowQuery.Older,
        fetch: suspend (AgentHistoryQuery) -> AgentHistoryResult,
    ): AgentHistoryResult {
        ensurePageActive()
        currentHead().requireHistoryBoundary(older.atHead)

        val plainQuery = AgentHistoryQuery.Window(older)
        if (older.beforeInclusive !in 1L..older.atHead.headIndex || older.size !in 1..HistoryPaging.MaxSize) {
            return executePlainOlder(plainQuery, older.atHead, epochToken = null, fetch = fetch)
        }

        val lookup = historyCache.loadOlderCandidates(
            agentId = agentId,
            revertClock = older.atHead.revertClock,
            beforeInclusive = older.beforeInclusive,
            limit = AgentHistoryQuery.CachedOlder.MaxCandidates,
        )
        currentCoroutineContext().ensureActive()
        ensurePageActive()

        val epochToken = lookup.epochToken
        val validCandidates = ArrayList<CachedHistoryWorkGroupSummary>(lookup.candidates.size)
        val invalidForQuery = mutableListOf<HistoryPosition>()
        val seenAnchors = HashSet<HistoryPosition>(lookup.candidates.size)
        for (candidate in lookup.candidates) {
            val valid = candidate.anchorPosition.commitIndex <= older.beforeInclusive &&
                candidate.anchorPosition.commitIndex <= older.atHead.headIndex &&
                candidate.positionRange.firstInclusive <= candidate.positionRange.lastInclusive &&
                candidate.positionRange.lastInclusive < candidate.anchorPosition &&
                seenAnchors.add(candidate.anchorPosition)
            if (valid) {
                validCandidates += candidate
            } else {
                invalidForQuery += candidate.anchorPosition
            }
        }
        if (invalidForQuery.isNotEmpty() && epochToken != null) {
            historyCache.revokeCandidates(agentId, older.atHead.revertClock, invalidForQuery, epochToken)
        }

        if (epochToken == null || validCandidates.isEmpty()) {
            return executePlainOlder(plainQuery, older.atHead, epochToken = epochToken, fetch = fetch)
        }

        val cachedQuery = AgentHistoryQuery.CachedOlder(
            atHead = older.atHead,
            beforeInclusive = older.beforeInclusive,
            size = older.size,
            candidates = validCandidates.map { summary ->
                AgentHistoryQuery.CachedOlder.Candidate(
                    anchorPosition = summary.anchorPosition,
                    firstPosition = summary.positionRange.firstInclusive,
                    lastPosition = summary.positionRange.lastInclusive,
                )
            },
        )
        val rawResult = fetch(cachedQuery)
        currentCoroutineContext().ensureActive()
        ensurePageActive()
        check(rawResult.head == older.atHead) { "History returned a different cut." }
        checkGeneration(rawResult.head)
        check(rawResult is AgentHistoryResult.CachedOlder) {
            "Expected CachedOlder result for CachedOlder query."
        }

        if (rawResult.reusedAnchors.isEmpty()) {
            val windowResult = AgentHistoryResult.Window(
                head = rawResult.head,
                window = rawResult.window,
                lastStreamInvalidatingIndex = rawResult.lastStreamInvalidatingIndex,
            )
            acceptWindowHead(windowResult.head)
            onGenerationChanged(windowResult.head.revertClock)
            if (isAuthorizedAndActive() && historyCache.isEpochTokenCurrent(epochToken)) {
                registerOlderTicket(
                    result = windowResult,
                    revertClock = older.atHead.revertClock,
                    epochToken = epochToken,
                    reusedGroups = emptyList(),
                    computedSummaries = extractComputedSealedSummaries(windowResult.window, emptySet()),
                )
            }
            return windowResult
        }

        // Reused anchors require local cache restoration; verify authorization and active epoch first.
        if (!isAuthorizedAndActive()) {
            error("History binding is no longer authorized to restore cached older rows.")
        }
        if (!historyCache.isEpochTokenCurrent(epochToken)) {
            OlderCacheLogger.info {
                "Agent #${agentId.value} cache epoch changed while CachedOlder was in flight; running one cold read."
            }
            return executeSingleAuthorizedColdRead(
                plainQuery = plainQuery,
                targetHead = older.atHead,
                epochToken = null,
                fetch = fetch,
            )
        }

        when (val restored = restoreCachedOlderWindow(rawResult, older, validCandidates)) {
            is RestorationOutcome.Restored -> {
                if (!isAuthorizedAndActive()) {
                    error("History binding is no longer authorized to accept restored older rows.")
                }
                if (!historyCache.isEpochTokenCurrent(epochToken)) {
                    return executeSingleAuthorizedColdRead(
                        plainQuery = plainQuery,
                        targetHead = older.atHead,
                        epochToken = null,
                        fetch = fetch,
                    )
                }
                val windowResult = AgentHistoryResult.Window(
                    head = rawResult.head,
                    window = restored.window,
                    lastStreamInvalidatingIndex = rawResult.lastStreamInvalidatingIndex,
                )
                acceptWindowHead(windowResult.head)
                onGenerationChanged(windowResult.head.revertClock)
                registerOlderTicket(
                    result = windowResult,
                    revertClock = older.atHead.revertClock,
                    epochToken = epochToken,
                    reusedGroups = restored.reusedGroups,
                    computedSummaries = extractComputedSealedSummaries(restored.window, restored.reusedAnchors),
                )
                return windowResult
            }
            is RestorationOutcome.Inconsistent -> {
                OlderCacheLogger.warn {
                    "Agent #${agentId.value} cached older restoration failed (${restored.reason}); quarantining and running one cold read."
                }
                if (restored.offendingAnchors.isNotEmpty()) {
                    historyCache.revokeCandidates(
                        agentId = agentId,
                        revertClock = older.atHead.revertClock,
                        anchors = restored.offendingAnchors,
                        epochToken = epochToken,
                    )
                }
                return executeSingleAuthorizedColdRead(
                    plainQuery = plainQuery,
                    targetHead = older.atHead,
                    epochToken = epochToken,
                    fetch = fetch,
                )
            }
        }
    }

    suspend fun readGroup(
        query: AgentHistoryQuery.Group,
        fetch: suspend (AgentHistoryQuery) -> AgentHistoryResult,
    ): AgentHistoryResult {
        ensurePageActive()
        currentHead().requireHistoryBoundary(query.atHead)

        val key = ReusedGroupKey(query.atHead.revertClock, query.groupRange)
        val tracked = acceptedReusedGroups.value[key]

        val result = try {
            fetch(query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (tracked != null && failure.isExpansionRangeContradiction()) {
                revokeTrackedReusedGroup(tracked)
            }
            throw failure
        }

        currentCoroutineContext().ensureActive()
        ensurePageActive()
        check(result.head == query.atHead) { "History returned a different cut." }
        checkGeneration(result.head)

        if (tracked != null && result is AgentHistoryResult.Group) {
            if (contradictsCachedGroup(tracked, result)) {
                OlderCacheLogger.warn {
                    "Agent #${agentId.value} work group expansion contradicted cached summary at ${tracked.anchorPosition}; revoking candidate."
                }
                revokeTrackedReusedGroup(tracked)
                error("Cached history work group at ${tracked.anchorPosition} contradicted authoritative expansion.")
            }
            acceptedReusedGroups.update { it - key }
        }
        return result
    }

    fun onOlderResultSettled(result: AgentHistoryResult, accepted: Boolean) {
        var matched: PendingOlderTicket? = null
        pendingTickets.update { current ->
            matched = null
            val index = current.indexOfFirst { it.resultRef === result }
            if (index < 0) return@update current
            matched = current[index]
            current.filterIndexed { i, _ -> i != index }
        }
        val ticket = matched ?: return
        if (!accepted) return
        if (!isAuthorizedAndActive()) return
        val head = try {
            currentHead()
        } catch (_: Throwable) {
            return
        }
        if (head.revertClock != ticket.revertClock) return
        if (!historyCache.isEpochTokenCurrent(ticket.epochToken)) return

        if (ticket.reusedGroups.isNotEmpty()) {
            recordAcceptedReusedGroups(ticket.revertClock, ticket.reusedGroups)
        }
        if (ticket.computedSummaries.isNotEmpty()) {
            historyCache.submitComputedSummaries(
                epochToken = ticket.epochToken,
                agentId = agentId,
                revertClock = ticket.revertClock,
                summaries = ticket.computedSummaries,
            )
        }
    }

    fun onGenerationChanged(currentRevertClock: RevertClock) {
        pendingTickets.update { current ->
            if (current.all { it.revertClock == currentRevertClock }) current
            else current.filter { it.revertClock == currentRevertClock }
        }
        acceptedReusedGroups.update { current ->
            if (current.keys.all { it.revertClock == currentRevertClock }) current
            else current.filterKeys { it.revertClock == currentRevertClock }
        }
    }

    fun clearAllState() {
        pendingTickets.value = emptyList()
        acceptedReusedGroups.value = emptyMap()
    }

    private suspend fun executePlainOlder(
        plainQuery: AgentHistoryQuery.Window,
        targetHead: TimelineHead,
        epochToken: ClientCacheEpochToken?,
        fetch: suspend (AgentHistoryQuery) -> AgentHistoryResult,
    ): AgentHistoryResult {
        val result = fetch(plainQuery)
        currentCoroutineContext().ensureActive()
        ensurePageActive()
        check(result.head == targetHead) { "History returned a different cut." }
        if (result is AgentHistoryResult.Window || result is AgentHistoryResult.NoWindow) {
            acceptWindowHead(result.head)
            onGenerationChanged(result.head.revertClock)
        } else {
            checkGeneration(result.head)
        }
        if (result is AgentHistoryResult.Window && epochToken != null &&
            isAuthorizedAndActive() && historyCache.isEpochTokenCurrent(epochToken)
        ) {
            registerOlderTicket(
                result = result,
                revertClock = targetHead.revertClock,
                epochToken = epochToken,
                reusedGroups = emptyList(),
                computedSummaries = extractComputedSealedSummaries(result.window, emptySet()),
            )
        }
        return result
    }

    private suspend fun executeSingleAuthorizedColdRead(
        plainQuery: AgentHistoryQuery.Window,
        targetHead: TimelineHead,
        epochToken: ClientCacheEpochToken?,
        fetch: suspend (AgentHistoryQuery) -> AgentHistoryResult,
    ): AgentHistoryResult {
        currentCoroutineContext().ensureActive()
        ensurePageActive()
        if (!isAuthorizedAndActive()) {
            error("Workspace authorization changed before cold history recovery.")
        }
        checkGeneration(targetHead)
        currentHead().requireHistoryBoundary(targetHead)
        return executePlainOlder(
            plainQuery = plainQuery,
            targetHead = targetHead,
            epochToken = epochToken?.takeIf { historyCache.isEpochTokenCurrent(it) },
            fetch = fetch,
        )
    }

    private fun restoreCachedOlderWindow(
        rawResult: AgentHistoryResult.CachedOlder,
        older: WindowQuery.Older,
        lockedCandidates: List<CachedHistoryWorkGroupSummary>,
    ): RestorationOutcome {
        val lockedByAnchor = lockedCandidates.associateBy { it.anchorPosition }
        val reusedAnchors = rawResult.reusedAnchors
        val sealedThrough = rawResult.window.openBoundary.sealedThrough
            ?: return RestorationOutcome.Inconsistent(
                reason = "missing sealedThrough for reused anchors",
                offendingAnchors = reusedAnchors.filter { it in lockedByAnchor },
            )
        if (reusedAnchors.size > lockedCandidates.size ||
            reusedAnchors.size > AgentHistoryQuery.CachedOlder.MaxCandidates
        ) {
            return RestorationOutcome.Inconsistent(
                reason = "reused anchor count exceeds locked candidates",
                offendingAnchors = lockedCandidates.map { it.anchorPosition },
            )
        }

        val reusedSet = HashSet<HistoryPosition>(reusedAnchors.size)
        var previousAnchor: HistoryPosition? = null
        for (anchor in reusedAnchors) {
            val summary = lockedByAnchor[anchor]
                ?: return RestorationOutcome.Inconsistent(
                    reason = "reused anchor $anchor missing from locked candidates",
                    offendingAnchors = candidatesToQuarantineOnGlobalMismatch(reusedAnchors, lockedCandidates),
                )
            if (!reusedSet.add(anchor)) {
                return RestorationOutcome.Inconsistent(
                    reason = "duplicate reused anchor $anchor",
                    offendingAnchors = reusedAnchors.filter { it in lockedByAnchor },
                )
            }
            if (previousAnchor != null && anchor >= previousAnchor) {
                return RestorationOutcome.Inconsistent(
                    reason = "reused anchors not strictly descending",
                    offendingAnchors = reusedAnchors.filter { it in lockedByAnchor },
                )
            }
            if (anchor.commitIndex > older.beforeInclusive ||
                anchor.commitIndex > rawResult.head.headIndex ||
                anchor > sealedThrough
            ) {
                return RestorationOutcome.Inconsistent(
                    reason = "reused anchor $anchor outside sealed/query bounds",
                    offendingAnchors = listOf(anchor),
                )
            }
            if (summary.anchorPosition != anchor ||
                summary.positionRange.firstInclusive > summary.positionRange.lastInclusive ||
                summary.positionRange.lastInclusive >= anchor ||
                summary.totalCount < ClientCacheBudget.MinHistoryWorkGroupTotalCount.toLong() ||
                !summary.groupElapsed.isFinite() || summary.groupElapsed.isNegative() ||
                !summary.anchorElapsed.isFinite() || summary.anchorElapsed.isNegative()
            ) {
                return RestorationOutcome.Inconsistent(
                    reason = "locked summary failed invariants at $anchor",
                    offendingAnchors = listOf(anchor),
                )
            }
            previousAnchor = anchor
        }

        if (rawResult.window.expandedGroups.any { it.anchorPosition in reusedSet }) {
            return RestorationOutcome.Inconsistent(
                reason = "expandedGroups references a reused anchor",
                offendingAnchors = reusedAnchors,
            )
        }

        val items = rawResult.window.items
        val restoredItems = ArrayList<UnitRow>(items.size + reusedAnchors.size)
        val matchedAnchors = ArrayList<HistoryPosition>(reusedAnchors.size)
        val reusedGroups = ArrayList<AcceptedReusedGroup>(reusedAnchors.size)

        for (index in items.indices) {
            val item = items[index]
            when (item) {
                is UnitRow.WorkGroup -> {
                    if (item.anchorPosition in reusedSet) {
                        return RestorationOutcome.Inconsistent(
                            reason = "reused anchor ${item.anchorPosition} already has a WorkGroup row",
                            offendingAnchors = listOf(item.anchorPosition),
                        )
                    }
                    restoredItems += item
                }
                is UnitRow.Stable -> {
                    val anchor = item.row.position
                    if (anchor in reusedSet) {
                        val summary = lockedByAnchor.getValue(anchor)
                        if (item.row.createdAt == Instant.DISTANT_PAST && summary.anchorElapsed != Duration.ZERO) {
                            return RestorationOutcome.Inconsistent(
                                reason = "non-zero cached anchorElapsed for missing anchor timestamp at $anchor",
                                offendingAnchors = listOf(anchor),
                            )
                        }
                        val newerNeighbor = items.getOrNull(index - 1)
                        if (newerNeighbor != null && !strictlyAfterAnchor(newerNeighbor, anchor)) {
                            return RestorationOutcome.Inconsistent(
                                reason = "newer neighbor overlaps reused anchor $anchor",
                                offendingAnchors = listOf(anchor),
                            )
                        }
                        val olderNeighbor = items.getOrNull(index + 1)
                        if (olderNeighbor != null) {
                            val validOlderNeighbor = olderNeighbor is UnitRow.Stable &&
                                olderNeighbor.row.position < summary.positionRange.firstInclusive
                            if (!validOlderNeighbor) {
                                return RestorationOutcome.Inconsistent(
                                    reason = "older neighbor overlaps restored WorkGroup range at $anchor",
                                    offendingAnchors = listOf(anchor),
                                )
                            }
                        }
                        matchedAnchors += anchor
                        reusedGroups += AcceptedReusedGroup(
                            revertClock = older.atHead.revertClock,
                            anchorPosition = summary.anchorPosition,
                            positionRange = summary.positionRange,
                            itemCount = summary.itemCount,
                            progressNoteCount = summary.progressNoteCount,
                        )
                        // WindowView.items is newest-to-oldest: Stable(anchor) immediately precedes WorkGroup(anchor).
                        restoredItems += item.copy(elapsed = summary.anchorElapsed)
                        restoredItems += UnitRow.WorkGroup(
                            positionRange = summary.positionRange,
                            itemCount = summary.itemCount,
                            elapsed = summary.groupElapsed,
                            anchorPosition = summary.anchorPosition,
                            progressNoteCount = summary.progressNoteCount,
                        )
                    } else {
                        restoredItems += item
                    }
                }
                is UnitRow.ProgressNote -> {
                    restoredItems += item
                }
            }
        }

        if (matchedAnchors != reusedAnchors) {
            return RestorationOutcome.Inconsistent(
                reason = "reused anchors did not match Stable rows in window.items order",
                offendingAnchors = reusedAnchors,
            )
        }

        return RestorationOutcome.Restored(
            window = rawResult.window.copy(items = restoredItems),
            reusedAnchors = reusedSet,
            reusedGroups = reusedGroups,
        )
    }

    private fun extractComputedSealedSummaries(
        window: WindowView,
        reusedAnchors: Set<HistoryPosition>,
    ): List<CachedHistoryWorkGroupSummary> {
        val sealedThrough = window.openBoundary.sealedThrough ?: return emptyList()
        val items = window.items
        if (items.size < 2) return emptyList()
        val computed = mutableListOf<CachedHistoryWorkGroupSummary>()
        for (index in 1 until items.size) {
            val group = items[index] as? UnitRow.WorkGroup ?: continue
            if (group.anchorPosition > sealedThrough) continue
            if (group.anchorPosition in reusedAnchors) continue
            val adjacentStable = items[index - 1] as? UnitRow.Stable ?: continue
            if (adjacentStable.row.position != group.anchorPosition) continue
            val candidate = CachedHistoryWorkGroupSummary.fromSealedOrNull(
                workGroup = group,
                adjacentStableElapsed = adjacentStable.elapsed,
            ) ?: continue
            computed += candidate
        }
        return computed
    }

    private fun registerOlderTicket(
        result: AgentHistoryResult,
        revertClock: RevertClock,
        epochToken: ClientCacheEpochToken,
        reusedGroups: List<AcceptedReusedGroup>,
        computedSummaries: List<CachedHistoryWorkGroupSummary>,
    ) {
        if (reusedGroups.isEmpty() && computedSummaries.isEmpty()) return
        val ticket = PendingOlderTicket(
            resultRef = result,
            revertClock = revertClock,
            epochToken = epochToken,
            reusedGroups = reusedGroups,
            computedSummaries = computedSummaries,
        )
        pendingTickets.update { current ->
            val kept = current.filter { it.revertClock == revertClock && it.resultRef !== result }
            val updated = kept + ticket
            if (updated.size > MaxPendingOlderTickets) updated.takeLast(MaxPendingOlderTickets) else updated
        }
    }

    private fun recordAcceptedReusedGroups(
        revertClock: RevertClock,
        groups: List<AcceptedReusedGroup>,
    ) {
        acceptedReusedGroups.update { current ->
            val next = LinkedHashMap<ReusedGroupKey, AcceptedReusedGroup>()
            for ((k, v) in current) {
                if (k.revertClock == revertClock) next[k] = v
            }
            for (group in groups) {
                val key = ReusedGroupKey(group.revertClock, group.positionRange)
                next.remove(key)
                next[key] = group
            }
            while (next.size > ClientCacheBudget.MaxEntries) {
                val oldestKey = next.keys.first()
                next.remove(oldestKey)
            }
            next
        }
    }

    private fun revokeTrackedReusedGroup(tracked: AcceptedReusedGroup) {
        val key = ReusedGroupKey(tracked.revertClock, tracked.positionRange)
        acceptedReusedGroups.update { it - key }
        historyCache.revokeCandidates(
            agentId = agentId,
            revertClock = tracked.revertClock,
            anchors = listOf(tracked.anchorPosition),
        )
    }

    private fun contradictsCachedGroup(
        tracked: AcceptedReusedGroup,
        group: AgentHistoryResult.Group,
    ): Boolean {
        val actualProgressNoteCount = group.progressNotes.size
        val actualWorkItemCount = group.items.size.toLong() +
            group.progressNotes.sumOf { it.itemCount.toLong() }
        if (actualProgressNoteCount != tracked.progressNoteCount) return true
        if (actualWorkItemCount != tracked.itemCount.toLong()) return true

        var minPos: HistoryPosition? = null
        var maxPos: HistoryPosition? = null
        fun record(pos: HistoryPosition) {
            val currentMin = minPos
            if (currentMin == null || pos < currentMin) minPos = pos
            val currentMax = maxPos
            if (currentMax == null || pos > currentMax) maxPos = pos
        }
        for (item in group.items) {
            record(item.row.position)
        }
        for (note in group.progressNotes) {
            record(note.row.position)
            val range = note.workPositionRange
            if (range != null) {
                record(range.firstInclusive)
                record(range.lastInclusive)
            }
        }
        return minPos != tracked.positionRange.firstInclusive ||
            maxPos != tracked.positionRange.lastInclusive
    }
}

private fun strictlyAfterAnchor(item: UnitRow, anchor: HistoryPosition): Boolean = when (item) {
    is UnitRow.Stable -> item.row.position > anchor
    is UnitRow.WorkGroup -> item.positionRange.firstInclusive > anchor
    is UnitRow.ProgressNote -> {
        val range = item.workPositionRange
        item.row.position > anchor && (range == null || range.firstInclusive > anchor)
    }
}

private fun candidatesToQuarantineOnGlobalMismatch(
    reusedAnchors: List<HistoryPosition>,
    lockedCandidates: List<CachedHistoryWorkGroupSummary>,
): List<HistoryPosition> {
    val lockedSet = lockedCandidates.mapTo(HashSet()) { it.anchorPosition }
    val overlapping = reusedAnchors.filter { it in lockedSet }
    return if (overlapping.isNotEmpty()) overlapping else lockedCandidates.map { it.anchorPosition }
}

private fun Throwable.isExpansionRangeContradiction(): Boolean = when (this) {
    is InvalidHistoryBoundaryException -> true
    is BusinessCallException ->
        businessErrorCode == BusinessErrorCode.INVALID_HISTORY_BOUNDARY ||
            businessErrorCode == BusinessErrorCode.INVALID_REQUEST
    else -> false
}
