package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import kotlin.time.Duration

/**
 * Structured History cache value for one sealed [UnitRow.WorkGroup] and the chronologically
 * adjacent `Stable.elapsed` of its outer anchor.
 *
 * Excludes `Stable.row`, titles, `turnDuration`, expanded work items, and message/tool bodies.
 * Admission strictly requires `itemCount + progressNoteCount >= 32`, `positionRange.lastInclusive < anchorPosition`,
 * and finite non-negative durations.
 */
public data class CachedHistoryWorkGroupSummary(
    public val anchorPosition: HistoryPosition,
    public val positionRange: PositionSpan,
    public val itemCount: Int,
    public val progressNoteCount: Int,
    public val groupElapsed: Duration,
    public val anchorElapsed: Duration,
) {
    public val totalCount: Long
        get() = itemCount.toLong() + progressNoteCount.toLong()

    init {
        require(positionRange.lastInclusive < anchorPosition) {
            "WorkGroup range ${positionRange.firstInclusive}..${positionRange.lastInclusive} must strictly precede anchor $anchorPosition."
        }
        require(itemCount >= 0 && progressNoteCount >= 0) {
            "Invalid cached work-group counts: itemCount=$itemCount, progressNoteCount=$progressNoteCount."
        }
        require(totalCount >= ClientCacheBudget.MinHistoryWorkGroupTotalCount.toLong()) {
            "Sealed work-group total count $totalCount is below admission threshold ${ClientCacheBudget.MinHistoryWorkGroupTotalCount}."
        }
        require(groupElapsed.isFinite() && !groupElapsed.isNegative()) {
            "Invalid cached work-group elapsed duration: $groupElapsed."
        }
        require(anchorElapsed.isFinite() && !anchorElapsed.isNegative()) {
            "Invalid cached anchor elapsed duration: $anchorElapsed."
        }
    }

    public companion object {
        /**
         * Returns a validated [CachedHistoryWorkGroupSummary] if [workGroup] and
         * [adjacentStableElapsed] satisfy all Stage 3 admission rules, or `null` otherwise.
         */
        public fun fromSealedOrNull(
            workGroup: UnitRow.WorkGroup,
            adjacentStableElapsed: Duration,
        ): CachedHistoryWorkGroupSummary? {
            if (workGroup.itemCount < 0 || workGroup.progressNoteCount < 0) return null
            val total = workGroup.itemCount.toLong() + workGroup.progressNoteCount.toLong()
            if (total < ClientCacheBudget.MinHistoryWorkGroupTotalCount.toLong()) return null
            if (workGroup.positionRange.lastInclusive >= workGroup.anchorPosition) return null
            if (!workGroup.elapsed.isFinite() || workGroup.elapsed.isNegative()) return null
            if (!adjacentStableElapsed.isFinite() || adjacentStableElapsed.isNegative()) return null
            return CachedHistoryWorkGroupSummary(
                anchorPosition = workGroup.anchorPosition,
                positionRange = workGroup.positionRange,
                itemCount = workGroup.itemCount,
                progressNoteCount = workGroup.progressNoteCount,
                groupElapsed = workGroup.elapsed,
                anchorElapsed = adjacentStableElapsed,
            )
        }
    }
}

/** Classification of a foreground `WindowQuery.Older` cache lookup outcome. */
public enum class HistoryCacheLookupStatus {
    /** Database was ready and account epoch verified within the bounded foreground wait. */
    Ready,

    /** Database or account epoch was not yet ready; bypassed immediately without waiting. */
    BypassedNotReady,

    /** Foreground bounded wait (<= 16ms) elapsed; late database result will be discarded. */
    BypassedTimeout,

    /** Account binding was revoked, detached, epoch-mismatched, or the store was closed. */
    BypassedRevoked,

    /** Queue saturated, store disabled after fatal error, or read failed; bypassed safely. */
    BypassedUnavailable,

    /** Query arguments were outside valid history commit bounds (`beforeInclusive <= 0`). */
    BypassedInvalidQuery,
}

/**
 * Snapshot locked for a single `WindowQuery.Older` call.
 *
 * When [status] is [HistoryCacheLookupStatus.Ready], [epochToken] is non-null and [candidates]
 * contains 0..32 strictly validated summaries ordered descending by [CachedHistoryWorkGroupSummary.anchorPosition].
 * On any bypass status, [epochToken] is `null` and [candidates] is empty.
 */
public data class HistoryOlderCacheLookup(
    public val status: HistoryCacheLookupStatus,
    public val epochToken: ClientCacheEpochToken?,
    public val candidates: List<CachedHistoryWorkGroupSummary>,
) {
    init {
        if (status == HistoryCacheLookupStatus.Ready) {
            require(epochToken != null) { "Ready HistoryOlderCacheLookup requires a non-null epochToken." }
            require(candidates.size <= ClientCacheBudget.MaxHistoryOlderCandidates) {
                "HistoryOlderCacheLookup exceeded max candidate count ${ClientCacheBudget.MaxHistoryOlderCandidates}."
            }
        } else {
            require(epochToken == null && candidates.isEmpty()) {
                "Bypassed HistoryOlderCacheLookup must carry null epochToken and empty candidates."
            }
        }
    }

    /** Indexes the locked candidate list by unique anchor position for O(1) reconstruction checks. */
    public fun byAnchor(): Map<HistoryPosition, CachedHistoryWorkGroupSummary> =
        candidates.associateBy { it.anchorPosition }

    public companion object {
        public fun bypassed(status: HistoryCacheLookupStatus): HistoryOlderCacheLookup {
            require(status != HistoryCacheLookupStatus.Ready) {
                "Use HistoryOlderCacheLookup constructor with a valid epochToken for Ready status."
            }
            return HistoryOlderCacheLookup(
                status = status,
                epochToken = null,
                candidates = emptyList(),
            )
        }
    }
}

/**
 * Dedicated History-structure cache port exposed by [BoundClientCacheAccount] for S5 consumers.
 *
 * Intentionally independent of wire transport DTOs (`cached_older`); callers project locked
 * [CachedHistoryWorkGroupSummary] records to and from their transport layer.
 */
public interface HistorySummaryCachePort {
    /**
     * Non-blocking check that [epochToken] still matches this active binding and has not been
     * revoked, detached, epoch-mismatched, or closed.
     */
    public fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean

    /**
     * Fetches up to [limit] (clamped to `1..32`) valid cached sealed work-group summaries for
     * `([agentId], [revertClock])` with `anchorPosition.commitIndex <= beforeInclusive`, ordered
     * descending by `(anchor.commitIndex, anchor.partIndex)`.
     *
     * Waits at most [timeoutMillis] (clamped to `1..16` ms) on an independent result channel so
     * non-interruptible SQLite work never stalls the foreground. Never writes back or extends TTL
     * on valid hits, and never throws SQLite storage failures.
     */
    public suspend fun loadOlderCandidates(
        agentId: AgentId,
        revertClock: RevertClock,
        beforeInclusive: Long,
        limit: Int = ClientCacheBudget.MaxHistoryOlderCandidates,
        timeoutMillis: Long = ClientCacheBudget.ForegroundReadTimeoutMillis,
    ): HistoryOlderCacheLookup

    /**
     * Non-blocking, best-effort admission of newly computed qualifying sealed work-group summaries
     * after `loadOlder` accepts the page.
     *
     * Must only be called with non-hit, newly computed entries and the [epochToken] captured by
     * the corresponding [loadOlderCandidates] call. Coalesces writes by key, verifies the bound
     * epoch inside SQLite before writing, enforces the 2 MiB / 128-entry / 16 MiB / 24h TTL
     * budget, and silently drops writes when bypassed, revoked, closed, or saturated.
     */
    public fun submitComputedSummaries(
        epochToken: ClientCacheEpochToken?,
        agentId: AgentId,
        revertClock: RevertClock,
        summaries: Collection<CachedHistoryWorkGroupSummary>,
    )

    /**
     * Non-blocking, prioritized revocation of cached entries for [anchors] when response
     * reconstruction detects inconsistency or subsequent work-group expansion contradicts a cached
     * summary.
     *
     * If [epochToken] is provided, verifies it is still current; otherwise deletes strictly under
     * this binding's already-captured epoch without ever acquiring a newer epoch.
     */
    public fun revokeCandidates(
        agentId: AgentId,
        revertClock: RevertClock,
        anchors: Collection<HistoryPosition>,
        epochToken: ClientCacheEpochToken? = null,
    )
}
