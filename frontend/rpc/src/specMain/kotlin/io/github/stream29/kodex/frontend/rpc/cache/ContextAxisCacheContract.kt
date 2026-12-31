package io.github.stream29.kodex.frontend.rpc.cache

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ContextAxisBody
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextAxisSection
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.TimelineHead

/**
 * Structured Context Inspection cache value holding at most one latest full history structure
 * manifest per `(accountScope, businessProtocol, projectionKind, formatVersion, agentId, meterId)`.
 *
 * Strictly persists only [head], checkpoint metadata [cut] (`position`, `kind`, `ambiguous`),
 * and the ordered seven-field [items]. Never stores `savedPrefix`, templates, workspace sources,
 * paths, messages, tool text, previews, hover bodies, A73 snapshots, or credentials.
 */
public data class CachedContextAxisManifest(
    public val head: TimelineHead,
    public val meterId: String,
    public val cut: ContextCompactionCut?,
    public val items: List<ContextAxisItem>,
) {
    init {
        require(head.headIndex > 0L) {
            "CachedContextAxisManifest requires positive headIndex, got ${head.headIndex}."
        }
        require(isValidMeterId(meterId)) {
            "Invalid CachedContextAxisManifest meterId."
        }
        val validated = ContextAxisBody.Full(cut = cut, items = items)
        validated.cut?.let { compactionCut ->
            require(compactionCut.position.commitIndex <= head.headIndex) {
                "CachedContextAxisManifest cut ${compactionCut.position} exceeds head ${head.headIndex}."
            }
        }
        validated.items.lastOrNull()?.let { lastItem ->
            require(lastItem.commitIndex <= head.headIndex) {
                "CachedContextAxisManifest item ${lastItem.key} exceeds head ${head.headIndex}."
            }
        }
    }

    /** Reconstructs the validated [ContextAxisBody.Full] payload for online-verified display. */
    public fun toFullBody(): ContextAxisBody.Full = ContextAxisBody.Full(cut = cut, items = items)

    /**
     * Returns `true` if this manifest is eligible as a local `baseHead` candidate for an online
     * A68 `context_axis(atHead = targetHead, baseHead = head)` query under [expectedMeterId].
     */
    public fun canServeAsBaseFor(
        targetHead: TimelineHead,
        expectedMeterId: String = ContextInspectionContract.MeterId,
    ): Boolean =
        meterId == expectedMeterId &&
            head.revertClock == targetHead.revertClock &&
            head.headIndex in 1L..targetHead.headIndex

    public companion object {
        /** Maximum accepted length for a canonical context-inspection `meterId` record key. */
        public const val MaxMeterIdLength: Int = 128

        /** Returns `true` when [meterId] is a non-blank, control/whitespace-free identifier. */
        public fun isValidMeterId(meterId: String): Boolean =
            meterId.isNotBlank() &&
                meterId.length <= MaxMeterIdLength &&
                meterId.none { ch -> ch.isWhitespace() || ch.isISOControl() }

        /** Total monotonic ordering over `(revertClock, headIndex)` used for cache replacement. */
        public fun compareHeads(left: TimelineHead, right: TimelineHead): Int {
            left.revertClock.value.compareTo(right.revertClock.value).let { if (it != 0) return it }
            return left.headIndex.compareTo(right.headIndex)
        }

        /**
         * Builds a validated [CachedContextAxisManifest] from a complete [ContextAxisBody.Full],
         * or returns `null` if any bound or metadata invariant fails.
         */
        public fun fromFullOrNull(
            head: TimelineHead,
            meterId: String,
            body: ContextAxisBody.Full,
        ): CachedContextAxisManifest? {
            if (head.headIndex <= 0L || !isValidMeterId(meterId)) return null
            val cut = body.cut
            if (cut != null && cut.position.commitIndex > head.headIndex) return null
            val lastItem = body.items.lastOrNull()
            if (lastItem != null && lastItem.commitIndex > head.headIndex) return null
            return CachedContextAxisManifest(
                head = head,
                meterId = meterId,
                cut = cut,
                items = body.items.toList(),
            )
        }

        /**
         * Extracts a persistable [CachedContextAxisManifest] from an accepted
         * [AgentHistoryResult.ContextAxis] carrying [ContextAxisBody.Full], discarding
         * `savedPrefix`. Returns `null` for non-`Full` bodies or invalid metadata.
         */
        public fun fromAcceptedFullOrNull(
            result: AgentHistoryResult.ContextAxis,
        ): CachedContextAxisManifest? {
            val full = result.body as? ContextAxisBody.Full ?: return null
            return fromFullOrNull(head = result.head, meterId = result.meterId, body = full)
        }

        /**
         * Validates and merges an online [AgentHistoryResult.ContextAxis] carrying
         * [ContextAxisBody.Append] onto [base].
         *
         * Preserves [base.cut] (including its `ambiguous` flag), verifies `meterId`, `baseHead`,
         * `revertClock`, `lastCompactionIndex == base.cut?.position?.commitIndex`, direct-only
         * strictly ordered suffix keys, and the 8,192-item full-window limit. Never carries or
         * stores `savedPrefix`.
         */
        public fun mergeAcceptedAppend(
            base: CachedContextAxisManifest,
            result: AgentHistoryResult.ContextAxis,
        ): ContextAxisAppendMergeResult {
            val append = result.body as? ContextAxisBody.Append
                ?: return ContextAxisAppendMergeResult.Incompatible(
                    "Expected ContextAxisBody.Append for incremental merge.",
                )
            if (result.meterId != base.meterId) {
                return ContextAxisAppendMergeResult.Incompatible(
                    "Append meterId mismatch: expected '${base.meterId}', got '${result.meterId}'.",
                )
            }
            if (append.baseHead != base.head) {
                return ContextAxisAppendMergeResult.Incompatible(
                    "Append baseHead ${append.baseHead} does not match cached base ${base.head}.",
                )
            }
            if (result.head.revertClock != base.head.revertClock || result.head.headIndex < base.head.headIndex) {
                return ContextAxisAppendMergeResult.Incompatible(
                    "Append head ${result.head} does not advance cached base ${base.head}.",
                )
            }
            val expectedCompactionIndex = base.cut?.position?.commitIndex
            if (append.lastCompactionIndex != expectedCompactionIndex) {
                return ContextAxisAppendMergeResult.Incompatible(
                    "Append lastCompactionIndex=${append.lastCompactionIndex} contradicts cached cut=$expectedCompactionIndex.",
                )
            }
            if (result.head == base.head) {
                if (append.items.isNotEmpty()) {
                    return ContextAxisAppendMergeResult.Incompatible(
                        "Equal-head Append must not include additional items.",
                    )
                }
                return ContextAxisAppendMergeResult.EqualHeadHit(manifest = base)
            }
            val baseLastKey = base.items.lastOrNull()?.key
            var previousKey = baseLastKey
            for (item in append.items) {
                if (item.section != ContextAxisSection.Direct) {
                    return ContextAxisAppendMergeResult.Incompatible(
                        "Append item ${item.key} must be in Direct section.",
                    )
                }
                if (item.commitIndex <= base.head.headIndex || item.commitIndex > result.head.headIndex) {
                    return ContextAxisAppendMergeResult.Incompatible(
                        "Append item ${item.key} is outside (${base.head.headIndex}, ${result.head.headIndex}].",
                    )
                }
                val currentKey = item.key
                if (previousKey != null && previousKey >= currentKey) {
                    return ContextAxisAppendMergeResult.Incompatible(
                        "Append item $currentKey is not strictly ordered after $previousKey.",
                    )
                }
                previousKey = currentKey
            }
            val mergedSize = base.items.size.toLong() + append.items.size.toLong()
            if (mergedSize > ContextInspectionContract.MaxHistoryItems.toLong()) {
                return ContextAxisAppendMergeResult.ExceededItemLimit(
                    limit = ContextInspectionContract.MaxHistoryItems,
                    baseHead = base.head,
                )
            }
            val mergedItems = ArrayList<ContextAxisItem>(base.items.size + append.items.size)
            mergedItems.addAll(base.items)
            mergedItems.addAll(append.items)
            val merged = try {
                CachedContextAxisManifest(
                    head = result.head,
                    meterId = base.meterId,
                    cut = base.cut,
                    items = mergedItems,
                )
            } catch (failure: IllegalArgumentException) {
                return ContextAxisAppendMergeResult.Incompatible(
                    failure.message ?: "Merged ContextAxis manifest violated structural invariants.",
                )
            }
            return ContextAxisAppendMergeResult.Merged(manifest = merged)
        }
    }
}

/** Result of validating and merging an A68 `Append` payload onto a cached base manifest. */
public sealed interface ContextAxisAppendMergeResult {
    /**
     * Online equal-head verification succeeded with empty `Append`. Callers must reuse [manifest]
     * with the response's fresh `savedPrefix` and must NOT write back or renew cache TTL.
     */
    public data class EqualHeadHit(
        public val manifest: CachedContextAxisManifest,
    ) : ContextAxisAppendMergeResult

    /**
     * Forward-head `Append` merged cleanly into a complete manifest at the new head. Callers may
     * submit [manifest] to [ContextAxisCachePort.submitAcceptedManifest] only after accepting the
     * result for display.
     */
    public data class Merged(
        public val manifest: CachedContextAxisManifest,
    ) : ContextAxisAppendMergeResult

    /**
     * Merging the incremental suffix would exceed [limit] (8,192 items). Callers must remove the
     * exact old cached version via [ContextAxisCachePort.removeExactVersion] for [baseHead], must
     * not persist a partial graph, and must not display the stale graph as the new head.
     */
    public data class ExceededItemLimit(
        public val limit: Int,
        public val baseHead: TimelineHead,
    ) : ContextAxisAppendMergeResult

    /**
     * Candidate and `Append` response disagreed on continuity, cut position, ordering, or domain
     * bounds. Callers must quarantine the exact cached version via
     * [ContextAxisCachePort.removeExactVersion] and only fall back to one candidate-free cold read
     * when still authorized for the same valid target.
     */
    public data class Incompatible(
        public val reason: String,
    ) : ContextAxisAppendMergeResult
}

/** Classification of a foreground Context Inspection manifest cache lookup outcome. */
public enum class ContextAxisCacheLookupStatus {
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

    /** Query arguments were outside valid bounds (for example blank or control-bearing `meterId`). */
    BypassedInvalidQuery,
}

/**
 * Snapshot locked for a single Context Inspection `context_axis` read attempt.
 *
 * When [status] is [ContextAxisCacheLookupStatus.Ready], [epochToken] is non-null and [candidate]
 * carries at most one strictly validated latest manifest (or `null` on miss or corrupt-entry
 * quarantine). On any bypass status, [epochToken] and [candidate] are `null` and
 * [quarantinedCorruptEntry] is `false`.
 */
public data class ContextAxisCacheLookup(
    public val status: ContextAxisCacheLookupStatus,
    public val epochToken: ClientCacheEpochToken?,
    public val candidate: CachedContextAxisManifest?,
    public val quarantinedCorruptEntry: Boolean = false,
) {
    init {
        if (status == ContextAxisCacheLookupStatus.Ready) {
            require(epochToken != null) {
                "Ready ContextAxisCacheLookup requires a non-null epochToken."
            }
            if (quarantinedCorruptEntry) {
                require(candidate == null) {
                    "ContextAxisCacheLookup cannot carry both a valid candidate and quarantinedCorruptEntry."
                }
            }
        } else {
            require(epochToken == null && candidate == null && !quarantinedCorruptEntry) {
                "Bypassed ContextAxisCacheLookup must carry null epochToken, null candidate, and quarantinedCorruptEntry=false."
            }
        }
    }

    /**
     * Returns [candidate] if it is eligible to serve as `baseHead` for an online A68
     * `context_axis` query at [targetHead] under [expectedMeterId], or `null` otherwise.
     */
    public fun eligibleBaseCandidateFor(
        targetHead: TimelineHead,
        expectedMeterId: String = ContextInspectionContract.MeterId,
    ): CachedContextAxisManifest? =
        candidate?.takeIf { it.canServeAsBaseFor(targetHead = targetHead, expectedMeterId = expectedMeterId) }

    public companion object {
        public fun bypassed(status: ContextAxisCacheLookupStatus): ContextAxisCacheLookup {
            require(status != ContextAxisCacheLookupStatus.Ready) {
                "Use ContextAxisCacheLookup constructor with a valid epochToken for Ready status."
            }
            return ContextAxisCacheLookup(
                status = status,
                epochToken = null,
                candidate = null,
                quarantinedCorruptEntry = false,
            )
        }
    }
}

/**
 * Dedicated Context Inspection structure-manifest cache port exposed by [BoundClientCacheAccount]
 * on the shared SQLite cache owner.
 *
 * Strictly stores at most one latest full history structure manifest (`head`, `cut`, seven-field
 * `items`) per `(accountScope, businessProtocol, projectionKind, formatVersion, agentId, meterId)`.
 * Never accepts `savedPrefix`, workspace sources, text, previews, hover bodies, A73 snapshots, or
 * raw key-value bytes, and never shares or interferes with main History `WindowQuery.Older` rows.
 */
public interface ContextAxisCachePort {
    /**
     * Non-blocking check that [epochToken] still matches this active binding and has not been
     * revoked, detached, epoch-mismatched, or closed.
     */
    public fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean

    /**
     * Loads the latest non-expired valid [CachedContextAxisManifest] candidate for
     * `([agentId], [meterId])` within at most [timeoutMillis] (clamped to `1..16` ms).
     *
     * Pure read-only lookup: never writes back or extends TTL on valid hits, never throws SQLite
     * failures, and automatically schedules exact-version quarantine if a stored row fails
     * checksum or structural validation. Candidates must always be verified online via A68 before
     * display.
     */
    public suspend fun loadLatestCandidate(
        agentId: AgentId,
        meterId: String = ContextInspectionContract.MeterId,
        timeoutMillis: Long = ClientCacheBudget.ForegroundReadTimeoutMillis,
    ): ContextAxisCacheLookup

    /**
     * Non-blocking, best-effort monotonic writeback of a newly accepted full [manifest].
     *
     * Replaces any older `(revertClock, headIndex)` manifest in one SQLite transaction guarded by
     * [epochToken], never allows an older generation or earlier head to overwrite a newer one,
     * skips persistence without error if the encoded payload exceeds 2 MiB (or the store's payload
     * limit), does not renew TTL for an identical persisted entry, and shares the store's 128-entry
     * / 16 MiB / 24h TTL budget. Must not be called on read-only equal-head hits.
     */
    public fun submitAcceptedManifest(
        epochToken: ClientCacheEpochToken?,
        agentId: AgentId,
        manifest: CachedContextAxisManifest,
    )

    /**
     * Non-blocking, prioritized removal of the exact persisted `(revertClock, headIndex)` version
     * matching [head] for `([agentId], [meterId])`.
     *
     * Used when append merge exceeds 8,192 items, the server reports `TooManyItems`, or candidate
     * restoration detects inconsistency. Never deletes a newer persisted `(revertClock, headIndex)`
     * version. If [epochToken] is provided, verifies it is still current; otherwise deletes
     * strictly under this binding's already-captured epoch without ever acquiring a newer epoch.
     */
    public fun removeExactVersion(
        agentId: AgentId,
        meterId: String,
        head: TimelineHead,
        epochToken: ClientCacheEpochToken? = null,
    )
}
