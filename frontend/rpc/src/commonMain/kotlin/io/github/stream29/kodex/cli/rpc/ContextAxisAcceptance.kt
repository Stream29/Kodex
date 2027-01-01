package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ContextAxisBody
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextAxisSection
import io.github.stream29.kodex.agentstorage.contract.ContextCompactionCut
import io.github.stream29.kodex.agentstorage.contract.ContextFieldStatus
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextItemKind
import io.github.stream29.kodex.agentstorage.contract.ContextItemMeasure
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionDirectoryBaseline
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.toPersistentList

/**
 * Provenance of a validated baseline attached to an incremental A68 `context_axis` request.
 *
 * - [InMemoryAccepted]: already online-verified and accepted inside the currently open panel.
 * - [PersistentCandidate]: loaded from shared client SQLite cache; never displayed offline and
 *   always requires online A68 verification (`savedPrefix`, cut continuity, subject, permissions).
 */
internal enum class ContextAxisBaselineSource {
    InMemoryAccepted,
    PersistentCandidate,
}

/**
 * Complete, structurally validated history-axis manifest that is eligible for J3 client cache
 * persistence and incremental `baseHead` reuse.
 *
 * Contains ONLY the cache-allowlisted structural fields: [head], [meterId], display-only [cut]
 * metadata (`position`, `kind`, `ambiguous`), and ordered seven-field [items] (`size <= 8192`).
 * Explicitly excludes `savedPrefix`, templates, workspace sources, paths, message/tool bodies,
 * previews, hover payloads, A73 data, and credentials.
 *
 * Maps 1:1 to the dedicated `io.github.stream29.kodex.frontend.rpc.cache` model without adding
 * wire protocol types.
 */
internal data class ContextAxisStructure(
    val head: TimelineHead,
    val meterId: String,
    val cut: ContextCompactionCut?,
    val items: PersistentList<ContextAxisItem>,
) {
    init {
        val failure = findStructureFailure(
            head = head,
            meterId = meterId,
            cut = cut,
            items = items,
            expectedMeterId = null,
        )
        require(failure == null) {
            "Invalid ContextAxisStructure: $failure."
        }
    }
}

/** Locked baseline bound to a single incremental `AgentHistoryQuery.ContextAxis` call. */
internal data class ContextAxisBaseline(
    val structure: ContextAxisStructure,
    val source: ContextAxisBaselineSource,
    val baselineToken: ContextInspectionDirectoryBaseline? = null,
) {
    val head: TimelineHead
        get() = structure.head

    val meterId: String
        get() = structure.meterId

    val cut: ContextCompactionCut?
        get() = structure.cut

    val items: List<ContextAxisItem>
        get() = structure.items
}

/** Outcome of validating raw structural manifest fields (for example from SQLite cache). */
internal sealed interface ContextAxisStructureValidation {
    data class Valid(val structure: ContextAxisStructure) : ContextAxisStructureValidation
    data class Invalid(val reason: ContextAxisRejectionReason) : ContextAxisStructureValidation
}

/**
 * Pure request plan for inspecting [AgentHistoryQuery.ContextAxis] at a target head.
 *
 * Binding liveness, active-request replacement, authorization, epoch fencing, and actual network
 * or SQLite I/O remain strictly outside this pure layer in the coordinator.
 */
internal sealed interface ContextAxisQueryPlan {
    /** Target head is not initialized (`headIndex <= 0`); never send A68 `context_axis`. */
    data object InvalidTargetHead : ContextAxisQueryPlan

    /**
     * The currently open panel already holds an accepted online result for this exact target head
     * and meter; caller may reuse it without a network round-trip unless user explicitly refreshed.
     */
    data class ReuseInMemory(
        val structure: ContextAxisStructure,
    ) : ContextAxisQueryPlan

    /**
     * Issue [query] over A68. When [baseline] is non-null, `query.baseHead == baseline.head` and
     * the caller must pass the exact same [baseline] instance to [acceptContextAxisResult].
     */
    data class Fetch(
        val query: AgentHistoryQuery.ContextAxis,
        val baseline: ContextAxisBaseline?,
    ) : ContextAxisQueryPlan
}

/** How an accepted directory was produced by A68. */
internal enum class ContextAxisAcceptedOrigin {
    /** Server returned `ContextAxisBody.Full` (cold read or forward crossing a new compaction cut). */
    Full,

    /** Server confirmed equal-head `Append` with empty items and fresh `savedPrefix` (read-only hit). */
    EqualHeadRevalidated,

    /** Server returned forward `Append` strictly after `baseHead` without crossing a compaction cut. */
    ForwardAppend,
}

/**
 * Confirmed live panel directory ready for publication once the coordinator verifies binding,
 * operation instance, generation, and authorization.
 *
 * [savedPrefix] lives strictly in memory for the active panel and is never included in [structure]
 * or passed to SQLite cache persistence.
 */
internal data class AcceptedContextAxisDirectory(
    val structure: ContextAxisStructure,
    val savedPrefix: ContextSavedPrefix,
    val origin: ContextAxisAcceptedOrigin,
    val baselineToken: ContextInspectionDirectoryBaseline = ContextInspectionDirectoryBaseline(),
) {
    val head: TimelineHead
        get() = structure.head

    val meterId: String
        get() = structure.meterId

    val cut: ContextCompactionCut?
        get() = structure.cut

    val items: List<ContextAxisItem>
        get() = structure.items
}

/**
 * Host-independent cache persistence directive produced alongside acceptance or rejection.
 *
 * The coordinator enforces account/epoch fencing, the 2 MiB single-entry limit (skip write on
 * oversize without rejecting valid online display), and monotonic `(revertClock, headIndex)`
 * replacement in SQLite.
 */
internal sealed interface ContextAxisCacheEffect {
    /** Do not write, renew TTL, or evict (used on equal-head read-only hits and non-cache errors). */
    data object NoWrite : ContextAxisCacheEffect

    /**
     * Eligible for monotonic `(revertClock, headIndex)` replacement in SQLite with ONLY [structure]
     * (`head`, `meterId`, `cut`, 7-field `items`—never `savedPrefix` or bodies).
     */
    data class Persist(val structure: ContextAxisStructure) : ContextAxisCacheEffect

    /**
     * Remove the exact outdated version at [head] without storing any partial manifest (used when
     * advancing or merging exceeds the 8,192-item display cap).
     */
    data class EvictExact(val head: TimelineHead) : ContextAxisCacheEffect

    /**
     * Isolate and remove a corrupted or inconsistent persistent candidate at [head].
     */
    data class QuarantineExact(val head: TimelineHead) : ContextAxisCacheEffect
}

/** Closed rejection reason codes for A68 `context_axis` acceptance and candidate validation. */
internal enum class ContextAxisRejectionReason {
    UnexpectedResultVariant,
    InvalidHead,
    BlankMeterId,
    MeterIdMismatch,
    RevertClockMismatch,
    ResponseHeadMismatch,
    InvalidSavedPrefix,
    BaselineUnexpectedForColdQuery,
    MissingBaselineForIncrementalQuery,
    BaselineHeadMismatch,
    CorruptedBaselineCandidate,
    UnexpectedAppendWithoutBaseline,
    AppendBaseHeadMismatch,
    InvalidAppendCompactionIndex,
    AppendCompactionCutMismatch,
    NonEmptyEqualHeadAppend,
    ItemLimitExceeded,
    InvalidCutPosition,
    InvalidItem,
    NonDirectItemNotAtCut,
    AmbiguousCutHasNonDirectItem,
    DirectItemNotAfterCut,
    NonDirectItemWithoutCut,
    NonDirectItemInAppend,
    AppendItemOutOfRange,
    UnsortedOrDuplicateKeys,
    NonMonotonicSections,
    AppendOverlapsBaseline,
    InvalidTooManyItemsLimit,
}

/** Pure outcome of validating one A68 `context_axis` response against its request and baseline. */
internal sealed interface ContextAxisAcceptance {
    val cacheEffect: ContextAxisCacheEffect

    /** Complete validated directory ready for publication once coordinator liveness/auth checks pass. */
    data class Accepted(
        val directory: AcceptedContextAxisDirectory,
        override val cacheEffect: ContextAxisCacheEffect,
    ) : ContextAxisAcceptance

    /**
     * Window exceeds the product display cap (either reported directly by server `TooManyItems` or
     * detected client-side before merging `baseline.items + append.items > 8192`).
     *
     * Never carries partial items and never substitutes an older head for [head].
     */
    data class TooManyItems(
        val head: TimelineHead,
        val meterId: String,
        val savedPrefix: ContextSavedPrefix,
        val limit: Int,
        val exceededDuringMerge: Boolean,
        override val cacheEffect: ContextAxisCacheEffect,
    ) : ContextAxisAcceptance

    /**
     * Response or persistent candidate failed strict structural/continuity checks and must not be
     * merged or published.
     *
     * [allowSingleColdRetry] is `true` ONLY when a `PersistentCandidate` baseline proved corrupted
     * or inconsistent during `Append` recovery; the coordinator may then perform at most ONE cold
     * `Full` read (`baseHead = null`) ONLY if authorization, binding, and the same valid target
     * head still hold (never on revocation, cancellation, revert-clock drift, or protocol/meter
     * incompatibility).
     */
    data class Rejected(
        val reason: ContextAxisRejectionReason,
        override val cacheEffect: ContextAxisCacheEffect,
        val allowSingleColdRetry: Boolean,
    ) : ContextAxisAcceptance
}

/**
 * Total order over `(revertClock, headIndex)` used for monotonic cache replacement.
 *
 * Returns positive iff [incoming] is strictly newer than [existing] (`incoming.revertClock > existing.revertClock`,
 * or equal `revertClock` with `incoming.headIndex > existing.headIndex`). Equal heads return `0`
 * (read-only hits never overwrite or renew TTL).
 */
internal fun compareContextAxisHeadsMonotonic(
    existing: TimelineHead,
    incoming: TimelineHead,
): Int = incoming.revertClock.value.compareTo(existing.revertClock.value).takeIf { it != 0 }
    ?: incoming.headIndex.compareTo(existing.headIndex)

/** Returns `true` iff [incoming] strictly advances past [existing] under `(revertClock, headIndex)`. */
internal fun shouldReplaceCachedContextAxisHead(
    existing: TimelineHead,
    incoming: TimelineHead,
): Boolean = compareContextAxisHeadsMonotonic(existing, incoming) > 0

/**
 * Validates raw structural manifest fields (for example decoded from a `#11505` SQLite cache DTO)
 * without throwing on corrupted data.
 */
internal fun validateContextAxisStructure(
    head: TimelineHead,
    meterId: String,
    cut: ContextCompactionCut?,
    items: List<ContextAxisItem>,
    expectedMeterId: String = ContextInspectionContract.MeterId,
): ContextAxisStructureValidation {
    val failure = findStructureFailure(
        head = head,
        meterId = meterId,
        cut = cut,
        items = items,
        expectedMeterId = expectedMeterId,
    )
    if (failure != null) return ContextAxisStructureValidation.Invalid(failure)
    return ContextAxisStructureValidation.Valid(
        ContextAxisStructure(
            head = head,
            meterId = meterId,
            cut = cut,
            items = items.toPersistentList(),
        ),
    )
}

/**
 * Plans the A68 `context_axis` request for [targetHead] given optional in-memory and persistent
 * baselines.
 *
 * - Never queries `headIndex <= 0`.
 * - Reuses [inMemoryBaseline] directly only when `inMemoryBaseline.head == targetHead`, meter
 *   matches, and [forceOnlineRevalidate] is `false`.
 * - Always prefers an eligible [inMemoryBaseline] accepted during the currently open panel over
 *   a [persistentCandidate] (even if another view wrote a newer SQLite row), preserving baseline
 *   continuity for incremental graph reuse.
 * - Never reuses [persistentCandidate] offline: even on equal head, issues an online A68 query
 *   with `baseHead = persistentCandidate.head` so the server re-verifies subject, permissions,
 *   revert clock, cut continuity, and current `savedPrefix`.
 * - Falls back to cold `Full` (`baseHead = null`) on backward navigation, revert-clock change,
 *   or meter incompatibility without disturbing newer valid cache entries. Callers decoding a
 *   persistent cache row should validate it first via [validateContextAxisStructure] and
 *   quarantine any structurally invalid candidate before planning.
 */
internal fun planContextAxisQuery(
    targetHead: TimelineHead,
    inMemoryBaseline: ContextAxisStructure? = null,
    persistentCandidate: ContextAxisStructure? = null,
    forceOnlineRevalidate: Boolean = false,
    expectedMeterId: String = ContextInspectionContract.MeterId,
    inMemoryBaselineToken: ContextInspectionDirectoryBaseline? = null,
): ContextAxisQueryPlan {
    if (targetHead.headIndex <= 0L) return ContextAxisQueryPlan.InvalidTargetHead

    val validInMemory = inMemoryBaseline?.takeIf { candidate ->
        candidate.meterId == expectedMeterId
    }
    if (!forceOnlineRevalidate && validInMemory != null && validInMemory.head == targetHead) {
        return ContextAxisQueryPlan.ReuseInMemory(validInMemory)
    }

    val eligibleInMemory = validInMemory?.takeIf { candidate ->
        candidate.head.revertClock == targetHead.revertClock &&
            candidate.head.headIndex in 1L..targetHead.headIndex
    }
    val eligiblePersistent = persistentCandidate?.takeIf { candidate ->
        candidate.meterId == expectedMeterId &&
            candidate.head.revertClock == targetHead.revertClock &&
            candidate.head.headIndex in 1L..targetHead.headIndex
    }

    val selectedBaseline = when {
        eligibleInMemory != null -> ContextAxisBaseline(
            structure = eligibleInMemory,
            source = ContextAxisBaselineSource.InMemoryAccepted,
            baselineToken = inMemoryBaselineToken,
        )
        eligiblePersistent != null -> ContextAxisBaseline(
            structure = eligiblePersistent,
            source = ContextAxisBaselineSource.PersistentCandidate,
            baselineToken = null,
        )
        else -> null
    }

    return ContextAxisQueryPlan.Fetch(
        query = AgentHistoryQuery.ContextAxis(
            atHead = targetHead,
            baseHead = selectedBaseline?.head,
        ),
        baseline = selectedBaseline,
    )
}

/**
 * Pure backend-result acceptance rule for A68 `context_axis` (`Full`, `Append`, `TooManyItems`).
 *
 * Verifies exact response head, revert clock, meter ID, savedPrefix bounds, full structural
 * invariants, `Append` baseline/cut continuity, direct-only strictly-later real keys, strict
 * ordering without duplicates, and the 8,192-item merge cap before merging.
 */
internal fun acceptContextAxisResult(
    request: AgentHistoryQuery.ContextAxis,
    result: AgentHistoryResult,
    baseline: ContextAxisBaseline?,
    expectedMeterId: String = ContextInspectionContract.MeterId,
): ContextAxisAcceptance {
    if (result !is AgentHistoryResult.ContextAxis) {
        return reject(ContextAxisRejectionReason.UnexpectedResultVariant)
    }
    if (request.baseHead == null && baseline != null) {
        return reject(ContextAxisRejectionReason.BaselineUnexpectedForColdQuery)
    }
    if (request.baseHead != null && baseline == null) {
        return reject(ContextAxisRejectionReason.MissingBaselineForIncrementalQuery)
    }
    if (request.baseHead != null && baseline != null && baseline.head != request.baseHead) {
        return reject(ContextAxisRejectionReason.BaselineHeadMismatch)
    }
    if (expectedMeterId.isBlank() || result.meterId.isBlank()) {
        return reject(ContextAxisRejectionReason.BlankMeterId)
    }
    if (result.meterId != expectedMeterId) {
        return reject(ContextAxisRejectionReason.MeterIdMismatch)
    }
    if (result.head.headIndex <= 0L) {
        return reject(ContextAxisRejectionReason.InvalidHead)
    }
    if (result.head.revertClock != request.atHead.revertClock) {
        return reject(ContextAxisRejectionReason.RevertClockMismatch)
    }
    if (result.head.headIndex != request.atHead.headIndex) {
        return reject(ContextAxisRejectionReason.ResponseHeadMismatch)
    }
    if (!isValidSavedPrefix(result.savedPrefix, result.head)) {
        return reject(ContextAxisRejectionReason.InvalidSavedPrefix)
    }

    return when (val body = result.body) {
        is ContextAxisBody.Full -> acceptFullBody(result, body, expectedMeterId)
        is ContextAxisBody.Append -> acceptAppendBody(request, result, body, baseline, expectedMeterId)
        is ContextAxisBody.TooManyItems -> acceptTooManyItemsBody(result, body, baseline)
    }
}

private fun acceptFullBody(
    result: AgentHistoryResult.ContextAxis,
    body: ContextAxisBody.Full,
    expectedMeterId: String,
): ContextAxisAcceptance {
    val failure = findStructureFailure(
        head = result.head,
        meterId = result.meterId,
        cut = body.cut,
        items = body.items,
        expectedMeterId = expectedMeterId,
    )
    if (failure != null) return reject(failure)

    val structure = ContextAxisStructure(
        head = result.head,
        meterId = result.meterId,
        cut = body.cut,
        items = body.items.toPersistentList(),
    )
    return ContextAxisAcceptance.Accepted(
        directory = AcceptedContextAxisDirectory(
            structure = structure,
            savedPrefix = result.savedPrefix,
            origin = ContextAxisAcceptedOrigin.Full,
            baselineToken = ContextInspectionDirectoryBaseline(),
        ),
        cacheEffect = ContextAxisCacheEffect.Persist(structure),
    )
}

private fun acceptAppendBody(
    request: AgentHistoryQuery.ContextAxis,
    result: AgentHistoryResult.ContextAxis,
    body: ContextAxisBody.Append,
    baseline: ContextAxisBaseline?,
    expectedMeterId: String,
): ContextAxisAcceptance {
    if (request.baseHead == null || baseline == null) {
        return reject(ContextAxisRejectionReason.UnexpectedAppendWithoutBaseline)
    }
    if (baseline.meterId != expectedMeterId) {
        return reject(ContextAxisRejectionReason.MeterIdMismatch)
    }
    val baselineFailure = findStructureFailure(
        head = baseline.head,
        meterId = baseline.meterId,
        cut = baseline.cut,
        items = baseline.items,
        expectedMeterId = expectedMeterId,
    )
    if (baselineFailure != null) {
        return rejectWithCandidateRecovery(
            reason = ContextAxisRejectionReason.CorruptedBaselineCandidate,
            baseline = baseline,
        )
    }
    if (body.baseHead != baseline.head ||
        body.baseHead.revertClock != result.head.revertClock ||
        body.baseHead.headIndex !in 1L..result.head.headIndex
    ) {
        return reject(ContextAxisRejectionReason.AppendBaseHeadMismatch)
    }
    val lastCompactionIndex = body.lastCompactionIndex
    if (lastCompactionIndex != null && lastCompactionIndex !in 1L..body.baseHead.headIndex) {
        return reject(ContextAxisRejectionReason.InvalidAppendCompactionIndex)
    }
    val expectedLastCompaction = baseline.cut?.position?.commitIndex
    if (lastCompactionIndex != expectedLastCompaction) {
        return rejectWithCandidateRecovery(
            reason = ContextAxisRejectionReason.AppendCompactionCutMismatch,
            baseline = baseline,
        )
    }
    if (body.baseHead.headIndex == result.head.headIndex && body.items.isNotEmpty()) {
        return reject(ContextAxisRejectionReason.NonEmptyEqualHeadAppend)
    }
    if (body.items.size > ContextInspectionContract.MaxHistoryItems) {
        return reject(ContextAxisRejectionReason.ItemLimitExceeded)
    }

    var previous: ContextAxisItem? = null
    for (item in body.items) {
        if (!isValidAxisItem(item)) {
            return reject(ContextAxisRejectionReason.InvalidItem)
        }
        if (item.section != ContextAxisSection.Direct) {
            return reject(ContextAxisRejectionReason.NonDirectItemInAppend)
        }
        if (item.commitIndex <= body.baseHead.headIndex || item.commitIndex > result.head.headIndex) {
            return reject(ContextAxisRejectionReason.AppendItemOutOfRange)
        }
        if (previous != null && previous.key >= item.key) {
            return reject(ContextAxisRejectionReason.UnsortedOrDuplicateKeys)
        }
        previous = item
    }

    if (body.items.isNotEmpty()) {
        val firstNew = body.items.first()
        val baselineCut = baseline.cut
        if (baselineCut != null && firstNew.position <= baselineCut.position) {
            return rejectWithCandidateRecovery(
                reason = ContextAxisRejectionReason.AppendOverlapsBaseline,
                baseline = baseline,
            )
        }
        val baselineTail = baseline.items.lastOrNull()
        if (baselineTail != null && baselineTail.key >= firstNew.key) {
            return rejectWithCandidateRecovery(
                reason = ContextAxisRejectionReason.AppendOverlapsBaseline,
                baseline = baseline,
            )
        }
    }

    val mergedSize = baseline.items.size.toLong() + body.items.size.toLong()
    if (mergedSize > ContextInspectionContract.MaxHistoryItems.toLong()) {
        return ContextAxisAcceptance.TooManyItems(
            head = result.head,
            meterId = result.meterId,
            savedPrefix = result.savedPrefix,
            limit = ContextInspectionContract.MaxHistoryItems,
            exceededDuringMerge = true,
            cacheEffect = ContextAxisCacheEffect.EvictExact(baseline.head),
        )
    }

    val mergedItems: PersistentList<ContextAxisItem> = if (body.items.isEmpty()) {
        baseline.structure.items
    } else {
        baseline.structure.items.mutate { builder ->
            builder.addAll(body.items)
        }
    }
    val mergedStructure = ContextAxisStructure(
        head = result.head,
        meterId = result.meterId,
        cut = baseline.cut,
        items = mergedItems,
    )
    val isEqualHead = result.head.headIndex == body.baseHead.headIndex
    val nextBaselineToken =
        if (baseline.source == ContextAxisBaselineSource.InMemoryAccepted && baseline.baselineToken != null) {
            baseline.baselineToken
        } else {
            ContextInspectionDirectoryBaseline()
        }
    return ContextAxisAcceptance.Accepted(
        directory = AcceptedContextAxisDirectory(
            structure = mergedStructure,
            savedPrefix = result.savedPrefix,
            origin = if (isEqualHead) {
                ContextAxisAcceptedOrigin.EqualHeadRevalidated
            } else {
                ContextAxisAcceptedOrigin.ForwardAppend
            },
            baselineToken = nextBaselineToken,
        ),
        cacheEffect = if (isEqualHead) {
            ContextAxisCacheEffect.NoWrite
        } else {
            ContextAxisCacheEffect.Persist(mergedStructure)
        },
    )
}

private fun acceptTooManyItemsBody(
    result: AgentHistoryResult.ContextAxis,
    body: ContextAxisBody.TooManyItems,
    baseline: ContextAxisBaseline?,
): ContextAxisAcceptance {
    if (body.limit <= 0) {
        return reject(ContextAxisRejectionReason.InvalidTooManyItemsLimit)
    }
    return ContextAxisAcceptance.TooManyItems(
        head = result.head,
        meterId = result.meterId,
        savedPrefix = result.savedPrefix,
        limit = body.limit,
        exceededDuringMerge = false,
        cacheEffect = if (baseline != null) {
            ContextAxisCacheEffect.EvictExact(baseline.head)
        } else {
            ContextAxisCacheEffect.NoWrite
        },
    )
}

private fun findStructureFailure(
    head: TimelineHead,
    meterId: String,
    cut: ContextCompactionCut?,
    items: List<ContextAxisItem>,
    expectedMeterId: String?,
): ContextAxisRejectionReason? {
    if (head.headIndex <= 0L) return ContextAxisRejectionReason.InvalidHead
    if (meterId.isBlank()) return ContextAxisRejectionReason.BlankMeterId
    if (expectedMeterId != null && meterId != expectedMeterId) {
        return ContextAxisRejectionReason.MeterIdMismatch
    }
    if (items.size > ContextInspectionContract.MaxHistoryItems) {
        return ContextAxisRejectionReason.ItemLimitExceeded
    }
    if (cut != null && cut.position.commitIndex !in 1L..head.headIndex) {
        return ContextAxisRejectionReason.InvalidCutPosition
    }

    var previous: ContextAxisItem? = null
    for (item in items) {
        if (!isValidAxisItem(item) || item.commitIndex > head.headIndex) {
            return ContextAxisRejectionReason.InvalidItem
        }
        if (cut == null) {
            if (item.section != ContextAxisSection.Direct) {
                return ContextAxisRejectionReason.NonDirectItemWithoutCut
            }
        } else if (item.section == ContextAxisSection.Direct) {
            if (item.position <= cut.position) {
                return ContextAxisRejectionReason.DirectItemNotAfterCut
            }
        } else {
            if (cut.ambiguous) {
                return ContextAxisRejectionReason.AmbiguousCutHasNonDirectItem
            }
            if (item.position != cut.position) {
                return ContextAxisRejectionReason.NonDirectItemNotAtCut
            }
        }
        if (previous != null) {
            if (previous.section > item.section) {
                return ContextAxisRejectionReason.NonMonotonicSections
            }
            if (previous.key >= item.key) {
                return ContextAxisRejectionReason.UnsortedOrDuplicateKeys
            }
        }
        previous = item
    }
    return null
}

private fun isValidSavedPrefix(
    savedPrefix: ContextSavedPrefix,
    head: TimelineHead,
): Boolean {
    if (savedPrefix.settingsPosition.commitIndex !in 1L..head.headIndex) return false
    if (savedPrefix.runner == ContextRunnerKind.Acp) {
        if (savedPrefix.instructions != ContextFieldStatus.Absent ||
            savedPrefix.cwd != ContextFieldStatus.Absent
        ) {
            return false
        }
    }
    return true
}

private fun isValidAxisItem(item: ContextAxisItem): Boolean {
    if (item.commitIndex <= 0L || item.partIndex < 0 || item.slot < 0 || item.part < 0) return false
    if ((item.section == ContextAxisSection.Artifact || item.section == ContextAxisSection.Direct) &&
        item.slot != 0
    ) {
        return false
    }
    if ((item.section == ContextAxisSection.Artifact) != item.kind.isCompactionArtifact) {
        return false
    }
    if ((item.kind == ContextItemKind.CompactionNative ||
            item.kind == ContextItemKind.Reasoning ||
            item.kind == ContextItemKind.LegacyDeveloperMessage) &&
        item.measure !is ContextItemMeasure.Restricted
    ) {
        return false
    }
    if (item.kind == ContextItemKind.Unknown && item.measure != ContextItemMeasure.Unknown) {
        return false
    }
    val measure = item.measure
    if (measure is ContextItemMeasure.Measured && measure.estimatedTokens < 0L) return false
    return true
}

private fun reject(reason: ContextAxisRejectionReason): ContextAxisAcceptance.Rejected =
    ContextAxisAcceptance.Rejected(
        reason = reason,
        cacheEffect = ContextAxisCacheEffect.NoWrite,
        allowSingleColdRetry = false,
    )

private fun rejectWithCandidateRecovery(
    reason: ContextAxisRejectionReason,
    baseline: ContextAxisBaseline,
): ContextAxisAcceptance.Rejected = if (baseline.source == ContextAxisBaselineSource.PersistentCandidate) {
    ContextAxisAcceptance.Rejected(
        reason = reason,
        cacheEffect = ContextAxisCacheEffect.QuarantineExact(baseline.head),
        allowSingleColdRetry = true,
    )
} else {
    reject(reason)
}
