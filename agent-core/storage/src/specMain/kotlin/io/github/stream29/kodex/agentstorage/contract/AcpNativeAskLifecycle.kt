package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CancelUnfencedInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDetachInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionSummaryInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExternalSessionMissingInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchLlmInvalidationReason

/** Exact dispatch coordinates fencing ACP native ask creation and non-handover withdrawal. */
public data class AcpNativeAskDispatchFence(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val cursorCommitIndex: Long,
    public val cursorPartIndex: Int,
    public val externalSessionId: String,
) {
    init {
        require(cursorCommitIndex > 0L && cursorPartIndex >= 0) {
            "Invalid ACP dispatch cursor coordinate: ($cursorCommitIndex, $cursorPartIndex)."
        }
        require(externalSessionId.isNotBlank()) {
            "ACP dispatch externalSessionId must not be blank."
        }
    }
}

/** Recognizable rejection when an ACP dispatch cursor is no longer current while revert clock/turn stay valid. */
public class AcpNativeAskFenceMismatchException(
    message: String,
) : IllegalStateException(message)

/** Outcome of attempting narrow diff-based withdrawal for one undispatched-handover ACP cursor `C`. */
public enum class AcpNativeAskCleanupOutcome {
    NoDiff,
    Withdrawn,
    HandoverRetained,
    CursorInvalidated,
}

/** Effect a commit batch exerts on pending `AcpNative` asks bound to the pre-commit active ACP session. */
public sealed interface AcpNativeAskBatchEffect {
    public data object None : AcpNativeAskBatchEffect
    public data class Withdraw(public val externalSessionId: String) : AcpNativeAskBatchEffect
    public data class Unbind(public val externalSessionId: String) : AcpNativeAskBatchEffect

    /**
     * Safe detach for a superseded ACP session (e.g. local compaction or safe window replacement):
     * unbinds handed-over [handedOverAskIds] (`H`) so they remain answerable (`source = null`),
     * and withdraws every other pending native ask bound to [externalSessionId] (diff from `C`).
     */
    public data class Detach(
        public val externalSessionId: String,
        public val handedOverAskIds: Set<AskId>,
    ) : AcpNativeAskBatchEffect
}

private val AcpWithdrawingInvalidationReasons: Set<String> = setOf(
    ExternalSessionMissingInvalidationReason,
    CancelUnfencedInvalidationReason,
    CompactionSummaryInvalidationReason,
)

public fun AskUserEntry.isPendingAcpNative(): Boolean =
    isPending &&
        deliveryMode == AskUserDeliveryMode.SteerTurn &&
        source is AskUserSource.AcpNative

public fun AskUserEntry.isPendingAcpNativeFor(externalSessionId: String): Boolean =
    isPending &&
        deliveryMode == AskUserDeliveryMode.SteerTurn &&
        (source as? AskUserSource.AcpNative)?.externalSessionId == externalSessionId

/**
 * Removes pending `SteerTurn` `AcpNative` entries belonging to [externalSessionId].
 * When [baselineAskIds] is non-null, entries already present at the dispatch snapshot `C` are kept.
 * Returns `null` when no entry changes.
 */
public fun filterPendingAcpNativeAsks(
    entries: List<AskUserEntry>,
    externalSessionId: String,
    baselineAskIds: Set<AskId>? = null,
): List<AskUserEntry>? {
    if (entries.isEmpty()) return null
    val kept = entries.filterNot { entry ->
        entry.isPendingAcpNativeFor(externalSessionId) &&
            (baselineAskIds == null || entry.askId !in baselineAskIds)
    }
    return if (kept.size == entries.size) null else kept
}

/**
 * Clears `source = null` on pending `SteerTurn` `AcpNative` entries belonging to [externalSessionId],
 * preserving `askId`, `questions`, `createdAt`, and `deliveryMode`. Returns `null` when unchanged.
 */
public fun unbindAcpNativeAsks(
    entries: List<AskUserEntry>,
    externalSessionId: String,
): List<AskUserEntry>? {
    if (entries.isEmpty()) return null
    var changed = false
    val updated = entries.map { entry ->
        if (entry.isPendingAcpNativeFor(externalSessionId)) {
            changed = true
            entry.copy(source = null)
        } else {
            entry
        }
    }
    return if (changed) updated else null
}

/**
 * Safely detaches pending `SteerTurn` `AcpNative` entries for [externalSessionId]:
 * entries in [handedOverAskIds] (`H`) are unbound (`source = null`) and kept answerable, while
 * non-handed-over entries (created after dispatch cursor `C`) are withdrawn.
 * Returns `null` when no entry changes.
 */
public fun detachAcpNativeAsks(
    entries: List<AskUserEntry>,
    externalSessionId: String,
    handedOverAskIds: Set<AskId>,
): List<AskUserEntry>? {
    if (entries.isEmpty()) return null
    var changed = false
    val updated = buildList(entries.size) {
        for (entry in entries) {
            if (!entry.isPendingAcpNativeFor(externalSessionId)) {
                add(entry)
            } else if (entry.askId in handedOverAskIds) {
                changed = true
                add(entry.copy(source = null))
            } else {
                changed = true
            }
        }
    }
    return if (changed) updated else null
}

/**
 * Filters retained `AskUserSnapshot` entries during `revertTo`: removes pending `SynchronousCli`
 * entries and still-bound pending `AcpNative` entries while preserving answered entries and unbound
 * `SteerTurn` entries. Returns `null` when unchanged.
 */
public fun filterRetainedAsksOnRevert(
    entries: List<AskUserEntry>,
): List<AskUserEntry>? {
    if (entries.isEmpty()) return null
    val kept = entries.filterNot { entry ->
        (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SynchronousCli) ||
            entry.isPendingAcpNative()
    }
    return if (kept.size == entries.size) null else kept
}

/** Fast check avoiding active-cursor storage reads for commit batches that cannot affect ACP native asks. */
public fun List<AgentCommit>.mayAffectAcpNativeAsks(): Boolean = any { commit ->
    commit is IndexEvent.Steer.TurnAborted ||
        commit is Continuation.Invalid ||
        commit is CompactionPoint.Summary ||
        commit is CompactionPoint.Native
}

/**
 * Classifies how [commits] affects pending `AcpNative` asks bound to [previousActive].
 *
 * - Explicit [IndexEvent.Steer.TurnAborted] always withdraws [previousActive]'s pending native asks.
 * - A non-reuse `switch_llm` batch (containing [KodexAgentSettings] and [Continuation.Invalid] with
 *   [SwitchLlmInvalidationReason], without [CompactionPoint.Summary]/[CompactionPoint.Native] or a
 *   same-session [Continuation.Acp]) unbinds [previousActive]'s pending native asks (`source = null`).
 * - Summary/native compaction without a copied [Continuation.Acp] for the same session withdraws them.
 * - Confirmed `external_session_missing`, `cancel_unfenced`, or `compaction_summary` invalidations withdraw them.
 * - Switch checkpoints ([CompactionPoint.Repaired], [CompactionPoint.Pruned], [CompactionPoint.Handoff])
 *   are not treated as compaction drops, and arbitrary `Invalid` reasons or bare failures do not clear asks.
 */
public fun classifyAcpNativeAskBatchEffect(
    previousActive: Continuation.Acp?,
    commits: List<AgentCommit>,
): AcpNativeAskBatchEffect {
    val externalSessionId = previousActive?.externalSessionId ?: return AcpNativeAskBatchEffect.None
    if (commits.any { it is IndexEvent.Steer.TurnAborted }) {
        return AcpNativeAskBatchEffect.Withdraw(externalSessionId)
    }
    val invalid = commits.filterIsInstance<Continuation.Invalid>().singleOrNull()
    val hasSummaryOrNativeCompaction = commits.any { it is CompactionPoint.Summary || it is CompactionPoint.Native }
    val hasSameSessionCursor = commits.any { it is Continuation.Acp && it.externalSessionId == externalSessionId }
    if (invalid != null &&
        invalid.reason == SwitchLlmInvalidationReason &&
        !hasSummaryOrNativeCompaction &&
        !hasSameSessionCursor &&
        commits.any { it is KodexAgentSettings }
    ) {
        return AcpNativeAskBatchEffect.Unbind(externalSessionId)
    }
    if (invalid != null &&
        invalid.reason == CompactionDetachInvalidationReason &&
        !hasSameSessionCursor
    ) {
        return AcpNativeAskBatchEffect.Detach(externalSessionId, previousActive.waitingForAskIds.orEmpty())
    }
    if (hasSummaryOrNativeCompaction && !hasSameSessionCursor) {
        return AcpNativeAskBatchEffect.Withdraw(externalSessionId)
    }
    if (invalid != null && invalid.reason in AcpWithdrawingInvalidationReasons) {
        return AcpNativeAskBatchEffect.Withdraw(externalSessionId)
    }
    return AcpNativeAskBatchEffect.None
}

/**
 * Applies [effect] to [commits], appending at most one trailing [AskUserSnapshot] (or transforming
 * an existing in-batch [AskUserSnapshot] in place) when any entry changes. Preserves all existing
 * `partIndex` positions and source-event ID mappings.
 */
public fun applyAcpNativeAskBatchEffect(
    commits: List<AgentCommit>,
    effect: AcpNativeAskBatchEffect,
    latestEntries: List<AskUserEntry>,
): List<AgentCommit> {
    if (effect == AcpNativeAskBatchEffect.None) return commits
    val existingIndex = commits.indexOfFirst { it is AskUserSnapshot }
    val baseEntries = if (existingIndex >= 0) (commits[existingIndex] as AskUserSnapshot).entries else latestEntries
    val updated = when (effect) {
        AcpNativeAskBatchEffect.None -> null
        is AcpNativeAskBatchEffect.Withdraw -> filterPendingAcpNativeAsks(baseEntries, effect.externalSessionId)
        is AcpNativeAskBatchEffect.Unbind -> unbindAcpNativeAsks(baseEntries, effect.externalSessionId)
        is AcpNativeAskBatchEffect.Detach -> detachAcpNativeAsks(baseEntries, effect.externalSessionId, effect.handedOverAskIds)
    } ?: return commits
    return if (existingIndex >= 0) {
        commits.toMutableList().apply { set(existingIndex, AskUserSnapshot(updated)) }
    } else {
        commits + AskUserSnapshot(updated)
    }
}
