package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDetachInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus

/**
 * Thrown when an explicit `source_event_id` collides with an already-committed source or duplicates
 * another explicit source in the same write. The exception message omits raw source IDs and payloads;
 * when multiple sources collide, callers report the first colliding source in ascending `partIndex` order.
 */
public class DuplicateSourceEventException(
    public val sourceEventId: String,
) : IllegalStateException("Source event ID is already committed.")

/** Role-specific handling rules for `source_event_id` assignment within one atomic commit group. */
public enum class ExplicitSourcePolicy {
    /** Main commands (`commitIfAt`, `revertTo`, etc.): any explicit duplicate rejects the entire batch. */
    RejectBatch,

    /**
     * Failure batches: replay an existing primary failure receipt, remove only absorbed user
     * `ProgressNote` parts with re-indexed remaining sources, and reject any non-note collision.
     */
    AbsorbProgressNotes,

    /**
     * Derived dynamic-event identities only (never explicit command sources): keep terminal tool
     * absorber priority and skip already-committed inferred identities.
     */
    AbsorbInferredEvent,
}

/** Derived dynamic-event identity for a commit part when no explicit source ID is attached. */
public data class InferredSourceCandidate(
    public val sourceEventId: String,
    public val isTerminalToolAbsorber: Boolean,
) {
    init {
        require(sourceEventId.isNotBlank()) { "Inferred source event ID must not be blank." }
    }
}

/** Extracts the terminal-exit absorption candidate for [commit] using the backend's event-ID encoding. */
public fun inferTerminalExitSource(
    commit: AgentCommit,
    formatExitedEventId: (ScriptRunRef) -> String,
): InferredSourceCandidate? = when (commit) {
    is StableSpawnTerminal -> {
        val out = (commit.result as? StableSpawnTerminalResult.Output)?.value
        val ref = out?.terminalId
        if (ref != null && out.status != TerminalExecutionStatus.Running) {
            InferredSourceCandidate(formatExitedEventId(ref), isTerminalToolAbsorber = true)
        } else {
            null
        }
    }
    is StableScriptRunExitedEvent -> commit.terminalId?.let {
        InferredSourceCandidate(formatExitedEventId(it), isTerminalToolAbsorber = false)
    }
    else -> null
}

private fun validateExplicitSourceMap(
    commitCount: Int,
    explicitSourceEventIds: Map<Int, String>,
): List<Map.Entry<Int, String>> {
    val sorted = explicitSourceEventIds.entries.sortedBy { it.key }
    for ((partIndex, sourceEventId) in sorted) {
        require(partIndex in 0 until commitCount) {
            "Explicit source index $partIndex is out of bounds for batch size $commitCount."
        }
        require(sourceEventId.isNotBlank()) {
            "Explicit source event ID at part $partIndex must not be blank."
        }
    }
    return sorted
}

/**
 * Collects candidate explicit and inferred `source_event_id` values for [commits] so a backend can
 * run one lookup under its write lock before calling [resolveBatchSourceEventIds].
 *
 * Validates explicit part bounds/blankness and rejects duplicate explicit IDs in the same batch.
 */
public fun collectBatchSourceEventIdCandidates(
    commits: List<AgentCommit>,
    explicitSourceEventIds: Map<Int, String>,
    inferSource: (AgentCommit) -> InferredSourceCandidate? = { null },
): Set<String> {
    val sortedExplicit = validateExplicitSourceMap(commits.size, explicitSourceEventIds)
    val seenExplicit = LinkedHashSet<String>()
    val candidates = LinkedHashSet<String>()
    for ((_, sourceEventId) in sortedExplicit) {
        if (!seenExplicit.add(sourceEventId)) {
            throw DuplicateSourceEventException(sourceEventId)
        }
        candidates += sourceEventId
    }
    for ((partIndex, commit) in commits.withIndex()) {
        if (partIndex in explicitSourceEventIds) continue
        inferSource(commit)?.let { candidates += it.sourceEventId }
    }
    return candidates
}

/**
 * Resolves `partIndex -> source_event_id` for one commit group:
 * - Explicit sources enforce [ExplicitSourcePolicy.RejectBatch]: in-batch duplicates or collisions
 *   with [committedSourceEventIds] throw [DuplicateSourceEventException] (first colliding source in
 *   ascending `partIndex` order) and are never silently stripped to `null`.
 * - Inferred sources (parts without an explicit source ID) enforce
 *   [ExplicitSourcePolicy.AbsorbInferredEvent]: skip IDs already claimed explicitly or present in
 *   [committedSourceEventIds], and prefer the first `isTerminalToolAbsorber` candidate in ascending
 *   `partIndex` order.
 */
public fun resolveBatchSourceEventIds(
    commits: List<AgentCommit>,
    explicitSourceEventIds: Map<Int, String>,
    committedSourceEventIds: Set<String>,
    inferSource: (AgentCommit) -> InferredSourceCandidate? = { null },
): Map<Int, String> {
    val sortedExplicit = validateExplicitSourceMap(commits.size, explicitSourceEventIds)
    val assigned = LinkedHashMap<Int, String>()
    val seenExplicit = LinkedHashSet<String>()
    for ((partIndex, sourceEventId) in sortedExplicit) {
        if (sourceEventId in committedSourceEventIds || !seenExplicit.add(sourceEventId)) {
            throw DuplicateSourceEventException(sourceEventId)
        }
        assigned[partIndex] = sourceEventId
    }
    val inferredByEvent = LinkedHashMap<String, MutableList<Pair<Int, Boolean>>>()
    for ((partIndex, commit) in commits.withIndex()) {
        if (partIndex in explicitSourceEventIds) continue
        val candidate = inferSource(commit) ?: continue
        if (candidate.sourceEventId in seenExplicit || candidate.sourceEventId in committedSourceEventIds) continue
        inferredByEvent.getOrPut(candidate.sourceEventId) { mutableListOf() }
            .add(partIndex to candidate.isTerminalToolAbsorber)
    }
    for ((sourceEventId, entries) in inferredByEvent) {
        val winner = entries.firstOrNull { it.second } ?: entries.first()
        assigned[winner.first] = sourceEventId
    }
    return assigned
}

/** Input for an atomic failure settlement batch anchored by [primarySourceEventId]. */
public data class FailureBatchInput(
    public val commits: List<AgentCommit>,
    public val sourceEventIds: Map<Int, String>,
    public val primarySourceEventId: String,
) {
    init {
        require(commits.isNotEmpty()) { "Failure batch must not be empty." }
        require(primarySourceEventId.isNotBlank()) { "Primary failure source event ID must not be blank." }
        validateExplicitSourceMap(commits.size, sourceEventIds)
        val primaryIndices = sourceEventIds.entries.filter { it.value == primarySourceEventId }.map { it.key }
        require(primaryIndices.isNotEmpty()) {
            "Failure batch must map primarySourceEventId to a Completed.Failure commit."
        }
        require(primaryIndices.any { commits[it] is Completed.Failure }) {
            "Primary failure source event ID must map to a Completed.Failure commit."
        }
    }
}

/** Pure outcome of reconciling [FailureBatchInput] against committed sources under the write lock. */
public sealed interface FailureBatchPlan {
    /** Explicit sources from the input batch that are confirmed durable and safe to ACK. */
    public val ackableSourceEventIds: Set<String>

    public data class AlreadyCommitted(
        public val primarySourceEventId: String,
        override val ackableSourceEventIds: Set<String>,
    ) : FailureBatchPlan

    public data class Write(
        public val commits: List<AgentCommit>,
        public val sourceEventIds: Map<Int, String>,
        public val absorbedProgressNoteSourceEventIds: Set<String>,
        override val ackableSourceEventIds: Set<String>,
    ) : FailureBatchPlan {
        init {
            require(commits.isNotEmpty()) { "Failure batch write plan must not be empty." }
        }
    }
}

/**
 * Reconciles a failure batch against [committedSourceEventIds] under [ExplicitSourcePolicy.AbsorbProgressNotes]:
 * 1. Rejects any in-batch duplicate involving a non-note explicit source (including cross-role collisions
 *    between a user `ProgressNote` and a non-note part such as `FailureNotice` or `Completed.Failure`).
 * 2. If [FailureBatchInput.primarySourceEventId] is already committed, returns
 *    [FailureBatchPlan.AlreadyCommitted] with only the input's confirmed committed explicit sources.
 * 3. Otherwise, rejects any already-committed non-note explicit source with [DuplicateSourceEventException],
 *    removes only absorbed complete user `ProgressNote` parts ([HistoryProjectionScope.ProgressNotes]),
 *    and accurately remaps remaining explicit source indices.
 *
 * System notices (`systemNotice == true`) and all other non-note commits are never filtered as progress notes.
 */
public fun prepareFailureBatch(
    input: FailureBatchInput,
    committedSourceEventIds: Set<String>,
): FailureBatchPlan {
    val sortedExplicit = input.sourceEventIds.entries.sortedBy { it.key }
    val noteIds = HashSet<String>()
    val nonNoteIds = HashSet<String>()
    for ((partIndex, sourceEventId) in sortedExplicit) {
        if (HistoryProjectionScope.ProgressNotes.matches(input.commits[partIndex])) {
            if (sourceEventId in nonNoteIds) throw DuplicateSourceEventException(sourceEventId)
            noteIds += sourceEventId
        } else {
            if (sourceEventId in noteIds || !nonNoteIds.add(sourceEventId)) {
                throw DuplicateSourceEventException(sourceEventId)
            }
        }
    }
    if (input.primarySourceEventId in committedSourceEventIds) {
        val confirmed = sortedExplicit.mapNotNullTo(LinkedHashSet()) { (_, sourceEventId) ->
            sourceEventId.takeIf { it in committedSourceEventIds }
        }
        return FailureBatchPlan.AlreadyCommitted(
            primarySourceEventId = input.primarySourceEventId,
            ackableSourceEventIds = confirmed,
        )
    }
    for ((partIndex, sourceEventId) in sortedExplicit) {
        if (HistoryProjectionScope.ProgressNotes.matches(input.commits[partIndex])) continue
        if (sourceEventId in committedSourceEventIds) {
            throw DuplicateSourceEventException(sourceEventId)
        }
    }
    val seenNoteIds = committedSourceEventIds.toMutableSet()
    val filteredCommits = ArrayList<AgentCommit>(input.commits.size)
    val remappedSourceIds = LinkedHashMap<Int, String>()
    val absorbedNoteIds = LinkedHashSet<String>()
    val ackableIds = LinkedHashSet<String>()
    for ((partIndex, commit) in input.commits.withIndex()) {
        val explicitId = input.sourceEventIds[partIndex]
        val isUserProgressNote = HistoryProjectionScope.ProgressNotes.matches(commit)
        if (explicitId != null && isUserProgressNote && !seenNoteIds.add(explicitId)) {
            if (explicitId in committedSourceEventIds) absorbedNoteIds += explicitId
            ackableIds += explicitId
            continue
        }
        val newIndex = filteredCommits.size
        filteredCommits += commit
        if (explicitId != null) {
            remappedSourceIds[newIndex] = explicitId
            ackableIds += explicitId
        }
    }
    return FailureBatchPlan.Write(
        commits = filteredCommits,
        sourceEventIds = remappedSourceIds,
        absorbedProgressNoteSourceEventIds = absorbedNoteIds,
        ackableSourceEventIds = ackableIds,
    )
}

/**
 * Receipt returned by [MutableKodexAgentStorage.commitFailureBatchIfAt].
 * Unknown write outcomes must propagate as exceptions rather than fabricating a receipt.
 */
public sealed interface FailureBatchReceipt {
    public val commitIndex: Long
    public val ackableSourceEventIds: Set<String>

    /**
     * `true` iff the committing transaction verified the locked positive `turnClock` and canonical
     * `turn-failure:<revertClock>:<turnClock>` receipt and confirmed
     * `cancelling_handoff_pending = false` under the same write lock (never inferred from
     * `turn_status = 'parked'`; §3.4).
     */
    public val cancellingHandoffCleared: Boolean

    /** The primary failure source was already committed on a `Completed.Failure` row at [commitIndex]. */
    public data class AlreadyCommitted(
        override val commitIndex: Long,
        override val ackableSourceEventIds: Set<String>,
        override val cancellingHandoffCleared: Boolean,
    ) : FailureBatchReceipt {
        init {
            require(commitIndex > 0L) { "commitIndex must be positive: $commitIndex." }
        }
    }

    /** The failure batch was atomically persisted at [commitIndex] with the actual stored group [commits]. */
    public data class Written(
        override val commitIndex: Long,
        public val commits: List<AgentCommit>,
        override val ackableSourceEventIds: Set<String>,
        override val cancellingHandoffCleared: Boolean,
    ) : FailureBatchReceipt {
        init {
            require(commitIndex > 0L) { "commitIndex must be positive: $commitIndex." }
            require(commits.isNotEmpty()) { "Written failure batch must not be empty." }
        }
    }
}

/**
 * Encodes the canonical durable `source_event_id` (`"turn-failure:<revertClock>:<turnClock>"`)
 * proving that positive [turnClock] in timeline generation [revertClock] committed its
 * `Completed.Failure` settlement receipt (§3.4).
 */
public fun turnFailureReceiptSourceEventId(
    revertClock: RevertClock,
    turnClock: TurnClock,
): String {
    require(turnClock.value > 0L) {
        "Turn failure receipt requires a positive turnClock, got ${turnClock.value}."
    }
    return "turn-failure:${revertClock.value}:${turnClock.value}"
}

/**
 * Authoritative durable turn and cancelling-handoff state sampled from the storage's current agent
 * record (§3.4). [turnOpen] and [cancellingHandoffPending] are orthogonal: `turnOpen == false`
 * never proves that a cancelling handoff obligation for [turnClock] has been cleared.
 */
public data class TurnHandoffStatus(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val turnOpen: Boolean,
    public val cancellingHandoffPending: Boolean,
) {
    init {
        require(!turnOpen || turnClock.value > 0L) {
            "An open turn requires turnClock > 0, got ${turnClock.value}."
        }
        require(!cancellingHandoffPending || turnClock.value > 0L) {
            "A pending cancelling handoff requires turnClock > 0, got ${turnClock.value}."
        }
    }

    /**
     * Returns `true` iff this snapshot proves the durable handoff obligation for [expectedTurnClock]
     * is cleared (`turnClock == expectedTurnClock && !cancellingHandoffPending`). Never infers
     * clearance from `!turnOpen` and never matches a different or non-positive turn clock.
     */
    public fun isHandoffClearedFor(expectedTurnClock: TurnClock): Boolean =
        expectedTurnClock.value > 0L &&
            turnClock == expectedTurnClock &&
            !cancellingHandoffPending
}

/**
 * Four-branch durable settlement receipt for same-turn inherited cancelling settlement (§3.4):
 * [Written], [AlreadySettled], [SuccessWon], and [Unconfirmed].
 *
 * Only [Written], [AlreadySettled], and [SuccessWon] prove that the storage write transaction
 * verified locked `turn_clock == k` and committed `cancelling_handoff_pending = false` (never
 * inferred from `turn_status = 'parked'`), authorizing Redis `releaseAndWake(..., stopSettled = true)`.
 * [Unconfirmed] preserves both PG `cancelling_handoff_pending` and Redis retained state.
 */
public sealed interface CancellingHandoffSettlementReceipt {
    /** `true` iff the storage transaction proved `turn_clock == k && !cancelling_handoff_pending`. */
    public val allowsStopSettledRelease: Boolean
        get() = this !is Unconfirmed

    /**
     * [MutableKodexAgentStorage.commitFailureBatchIfAt] (`FailureBatchPlan.Write`) persisted the
     * real `Completed.Failure` batch and cleared `cancelling_handoff_pending = false` for
     * [turnClock] in the same transaction.
     */
    public data class Written(
        public val revertClock: RevertClock,
        public val turnClock: TurnClock,
        public val receipt: FailureBatchReceipt.Written,
    ) : CancellingHandoffSettlementReceipt {
        init {
            require(turnClock.value > 0L) {
                "Written handoff settlement requires a positive turnClock, got ${turnClock.value}."
            }
            require(receipt.cancellingHandoffCleared) {
                "Written handoff settlement requires receipt.cancellingHandoffCleared == true."
            }
        }
    }

    /**
     * Non-write settlement outcomes returned by
     * [MutableKodexAgentStorage.settleCancellingHandoffByEvidence]: never appends history, never
     * advances `durableVersion`, and never emits synthetic completion events (§3.4).
     */
    public sealed interface NonWrite : CancellingHandoffSettlementReceipt

    /**
     * Storage verified an existing `Completed.Failure` row carrying
     * `source_event_id = "turn-failure:<revertClock>:<turnClock>"` in the current valid history of
     * locked [revertClock] and cleared `cancelling_handoff_pending = false` for [turnClock] in the
     * same transaction without appending history or advancing `durableVersion`.
     */
    public data class AlreadySettled(
        public val revertClock: RevertClock,
        public val turnClock: TurnClock,
        public val commitIndex: Long,
        public val ackableSourceEventIds: Set<String> = emptySet(),
    ) : NonWrite {
        init {
            require(turnClock.value > 0L) {
                "AlreadySettled handoff settlement requires a positive turnClock, got ${turnClock.value}."
            }
            require(commitIndex > 0L) {
                "AlreadySettled handoff settlement requires a positive commitIndex, got $commitIndex."
            }
        }
    }

    /**
     * Storage verified under the write lock that the latest effective main-track execution state in
     * locked [revertClock] is `Completed.Success` at [successCommitIndex] strictly greater than
     * the valid `successLowerBound` for [revertClock], and conditionally cleared
     * `cancelling_handoff_pending = false` for [turnClock] without appending a synthetic failure,
     * advancing `durableVersion`, or emitting completion events.
     */
    public data class SuccessWon(
        public val revertClock: RevertClock,
        public val turnClock: TurnClock,
        public val successCommitIndex: MainTrackCommitIndex,
    ) : NonWrite {
        init {
            require(turnClock.value > 0L) {
                "SuccessWon handoff settlement requires a positive turnClock, got ${turnClock.value}."
            }
            require(successCommitIndex > 0L) {
                "SuccessWon handoff settlement requires a positive successCommitIndex, got $successCommitIndex."
            }
        }
    }

    /**
     * Clock alignment, valid `successLowerBound`, or terminal proof could not be established under
     * the write lock; `cancelling_handoff_pending` was not cleared and Redis retained state must
     * remain intact.
     */
    public data class Unconfirmed(
        public val actualRevertClock: RevertClock,
        public val actualTurnClock: TurnClock,
        public val cancellingHandoffPending: Boolean,
    ) : NonWrite
}

/** Role-tagged `source_event_id` prefix for standalone explicit user `Resume` keyed by delivery ID. */
public const val ExplicitResumeDeliverySourcePrefix: String = "resume:"

/** Role-tagged `source_event_id` prefix for standalone explicit user `Resume` when delivery ID is absent. */
public const val ExplicitResumeCommandSourcePrefix: String = "resume-command:"

/** Legacy delivery-based `source_event_id` prefix recognized on read for pre-WD34 `Resume` receipts. */
public const val LegacyControlDeliverySourcePrefix: String = "control-delivery:"

/**
 * Dedicated `source_event_id` prefix for manual-compaction ACP cursor pre-reclaim rows.
 * Strictly disjoint from `control:` terminal compaction receipts and `resume:`/`resume-command:`.
 */
public const val ManualCompactionPreReclaimSourcePrefix: String = "compact-pre-reclaim:"

private fun requireValidSourceToken(value: String, name: String): String {
    require(value.isNotBlank() && '\u0000' !in value) {
        "$name must be non-blank without NUL."
    }
    return value
}

private fun explicitResumeDeliveryIdOrNull(sourceEventId: String): String? {
    if ('\u0000' in sourceEventId || !sourceEventId.startsWith(ExplicitResumeDeliverySourcePrefix)) return null
    val suffix = sourceEventId.substring(ExplicitResumeDeliverySourcePrefix.length)
    return suffix.takeIf { it.isNotBlank() }
}

/**
 * Returns `true` iff a queued `Resume` control with [reason] and [interruptedAtIndex] represents
 * an independent explicit user resume rather than recovery or an interrupted-turn retry.
 */
public fun isStandaloneExplicitResume(
    reason: ResumeReason,
    interruptedAtIndex: Long? = null,
): Boolean = interruptedAtIndex == null && reason != ResumeReason.Recovery

/** Encodes `resume:<deliveryId>` for an independent explicit user `Resume`. */
public fun explicitResumeDeliverySourceId(deliveryId: String): String =
    "$ExplicitResumeDeliverySourcePrefix${requireValidSourceToken(deliveryId, "deliveryId")}"

/** Encodes `resume-command:<commandId>` for an independent explicit user `Resume` lacking a delivery ID. */
public fun explicitResumeCommandSourceId(commandId: String): String =
    "$ExplicitResumeCommandSourcePrefix${requireValidSourceToken(commandId, "commandId")}"

/** Encodes the legacy `control-delivery:<deliveryId>` receipt key written before WD34. */
public fun legacyControlDeliverySourceId(deliveryId: String): String =
    "$LegacyControlDeliverySourcePrefix${requireValidSourceToken(deliveryId, "deliveryId")}"

/**
 * Returns `true` iff [sourceEventId] carries an unambiguous WD34 standalone explicit `Resume`
 * role prefix (`resume:<deliveryId>` or `resume-command:<commandId>`).
 *
 * Legacy `control-delivery:`, `control:`, `compact-pre-reclaim:`, and `null` all return `false`
 * so ambiguous historical rows never refresh a sampling recovery segment.
 */
public fun isExplicitResumeSourceEventId(sourceEventId: String?): Boolean {
    if (sourceEventId == null || '\u0000' in sourceEventId) return false
    return when {
        sourceEventId.startsWith(ExplicitResumeDeliverySourcePrefix) ->
            sourceEventId.substring(ExplicitResumeDeliverySourcePrefix.length).isNotBlank()
        sourceEventId.startsWith(ExplicitResumeCommandSourcePrefix) ->
            sourceEventId.substring(ExplicitResumeCommandSourcePrefix.length).isNotBlank()
        else -> false
    }
}

/** Returns `true` iff [sourceEventId] is a well-formed legacy `control-delivery:<deliveryId>` key. */
public fun isLegacyControlDeliverySourceEventId(sourceEventId: String?): Boolean {
    if (sourceEventId == null || '\u0000' in sourceEventId) return false
    if (!sourceEventId.startsWith(LegacyControlDeliverySourcePrefix)) return false
    return sourceEventId.substring(LegacyControlDeliverySourcePrefix.length).isNotBlank()
}

/**
 * Returns `true` iff [commit] with persisted [sourceEventId] is a committed standalone explicit
 * user `Resume` boundary (excluding `Recovery`, `Revert`, control-attached resumes, and legacy
 * ambiguous rows).
 */
public fun isExplicitUserResumeCommit(
    commit: AgentCommit,
    sourceEventId: String?,
): Boolean =
    commit is Resume &&
        commit.reason != ResumeReason.Recovery &&
        isExplicitResumeSourceEventId(sourceEventId)

/**
 * Role-tagged write source and optional legacy delivery receipt key for one standalone explicit
 * user `Resume` control.
 */
public data class ExplicitResumeSource(
    public val writeSourceEventId: String,
    public val legacyDeliverySourceEventId: String?,
) {
    init {
        require(isExplicitResumeSourceEventId(writeSourceEventId)) {
            "writeSourceEventId must carry a valid explicit Resume role prefix."
        }
        val deliveryId = explicitResumeDeliveryIdOrNull(writeSourceEventId)
        if (deliveryId != null) {
            require(legacyDeliverySourceEventId == legacyControlDeliverySourceId(deliveryId)) {
                "Delivery-backed explicit Resume source must pair with its exact legacy control-delivery receipt ID."
            }
        } else {
            require(legacyDeliverySourceEventId == null) {
                "Command-backed explicit Resume source must not carry a legacy delivery receipt ID."
            }
        }
    }
}

/**
 * Resolves the role-tagged [ExplicitResumeSource] for a queued `Resume` control, or returns `null`
 * for `Recovery` / interrupted resumes that must not receive the standalone user-resume role.
 */
public fun explicitResumeSourceOrNull(
    commandId: String,
    deliveryId: String?,
    reason: ResumeReason,
    interruptedAtIndex: Long? = null,
): ExplicitResumeSource? {
    if (!isStandaloneExplicitResume(reason, interruptedAtIndex)) return null
    requireValidSourceToken(commandId, "commandId")
    if (deliveryId != null) {
        require('\u0000' !in deliveryId) { "deliveryId must not contain NUL." }
        if (deliveryId.isNotBlank()) {
            return ExplicitResumeSource(
                writeSourceEventId = explicitResumeDeliverySourceId(deliveryId),
                legacyDeliverySourceEventId = legacyControlDeliverySourceId(deliveryId),
            )
        }
    }
    return ExplicitResumeSource(
        writeSourceEventId = explicitResumeCommandSourceId(commandId),
        legacyDeliverySourceEventId = null,
    )
}

/**
 * Builds the single-part explicit `source_event_id` map for a standalone explicit user `Resume`
 * commit group (`[Resume]` or `[Snapshot.LlmSettings, Resume]` when clearing `pausedThrough`).
 *
 * Rejects `Recovery` resumes and control-attached groups containing checkpoints, completions, or
 * other unrelated commit parts.
 */
public fun explicitResumeSourceMap(
    commits: List<AgentCommit>,
    source: ExplicitResumeSource,
): Map<Int, String> {
    require(commits.isNotEmpty()) { "Explicit Resume commit batch must not be empty." }
    require(commits.all { it is Resume || it is KodexAgentSettings }) {
        "Standalone explicit Resume batch may contain only Resume and an optional pause-clearing Snapshot.LlmSettings."
    }
    require(commits.count { it is KodexAgentSettings } <= 1) {
        "Standalone explicit Resume batch may contain at most one Snapshot.LlmSettings part."
    }
    val resumeIndices = commits.indices.filter { commits[it] is Resume }
    require(resumeIndices.size == 1) {
        "Standalone explicit Resume batch must contain exactly one Resume part, found ${resumeIndices.size}."
    }
    val partIndex = resumeIndices.single()
    val resume = commits[partIndex] as Resume
    require(resume.reason != ResumeReason.Recovery) {
        "Explicit Resume source cannot be attached to a Recovery Resume."
    }
    return mapOf(partIndex to source.writeSourceEventId)
}

/**
 * Identity of an independent three-valued manual-compaction ACP cursor pre-reclaim row.
 * Never produces a `control:` source ID and never acts as a terminal compaction receipt.
 */
public data class ManualCompactionPreReclaimSource(
    public val commandId: String,
    public val resumeIntent: ResumeIntent,
) {
    init {
        requireValidSourceToken(commandId, "commandId")
    }

    public val sourceEventId: String
        get() = manualCompactionPreReclaimSourceId(commandId, resumeIntent)
}

/**
 * Encodes `compact-pre-reclaim:<resumeIntent.wireName>:<commandId>` for a manual-compaction ACP
 * cursor pre-reclaim row. Placing the fixed enum wire name before `commandId` keeps the encoding
 * injective even when `commandId` contains colons, and strictly disjoint from `control:`.
 */
public fun manualCompactionPreReclaimSourceId(
    commandId: String,
    resumeIntent: ResumeIntent,
): String = "$ManualCompactionPreReclaimSourcePrefix${resumeIntent.wireName}:${requireValidSourceToken(commandId, "commandId")}"

/** Returns all three [ResumeIntent]-keyed pre-reclaim source IDs for [commandId] in canonical order. */
public fun manualCompactionPreReclaimSourceIds(commandId: String): Map<ResumeIntent, String> {
    val validCommandId = requireValidSourceToken(commandId, "commandId")
    val result = LinkedHashMap<ResumeIntent, String>(ResumeIntent.entries.size)
    for (intent in ResumeIntent.entries) {
        result[intent] = "$ManualCompactionPreReclaimSourcePrefix${intent.wireName}:$validCommandId"
    }
    return result
}

/** Parses a `compact-pre-reclaim:<intent>:<commandId>` source key, or returns `null` if unmatched. */
public fun parseManualCompactionPreReclaimSourceId(sourceEventId: String?): ManualCompactionPreReclaimSource? {
    if (sourceEventId == null || '\u0000' in sourceEventId) return null
    if (!sourceEventId.startsWith(ManualCompactionPreReclaimSourcePrefix)) return null
    val remainder = sourceEventId.substring(ManualCompactionPreReclaimSourcePrefix.length)
    val separator = remainder.indexOf(':')
    if (separator <= 0 || separator >= remainder.lastIndex) return null
    val intentWireName = remainder.substring(0, separator)
    val commandId = remainder.substring(separator + 1)
    if (commandId.isBlank()) return null
    val intent = ResumeIntent.entries.firstOrNull { it.wireName == intentWireName } ?: return null
    return ManualCompactionPreReclaimSource(commandId = commandId, resumeIntent = intent)
}

/** Returns `true` iff [sourceEventId] belongs to the manual-compaction pre-reclaim namespace. */
public fun isManualCompactionPreReclaimSourceEventId(sourceEventId: String?): Boolean =
    parseManualCompactionPreReclaimSourceId(sourceEventId) != null

/** Returns `true` iff [commit] is the valid `Continuation.Invalid(compaction_detach)` pre-reclaim part. */
public fun isManualCompactionPreReclaimCommit(commit: AgentCommit): Boolean =
    commit is Continuation.Invalid && commit.reason == CompactionDetachInvalidationReason

/**
 * Builds the single-part explicit `source_event_id` map for a manual-compaction ACP cursor
 * pre-reclaim commit group.
 *
 * Requires exactly one `Continuation.Invalid(compaction_detach)` part, forbids terminal compaction
 * parts (`CompactionPoint`, `CompactionRejected`) or active continuations in the same
 * group, and binds only that exact part index (preserving multi-part groups such as a trailing
 * `Snapshot.AskUser`). Never emits a `control:` source ID.
 */
public fun manualCompactionPreReclaimSourceMap(
    commits: List<AgentCommit>,
    source: ManualCompactionPreReclaimSource,
): Map<Int, String> {
    require(commits.isNotEmpty()) { "Manual compaction pre-reclaim batch must not be empty." }
    require(commits.none { it is CompactionPoint || it is IndexEvent.NoSteer.CompactionRejected }) {
        "Manual compaction pre-reclaim batch must not contain terminal compaction commits."
    }
    require(commits.none { it is Continuation && it !is Continuation.Invalid }) {
        "Manual compaction pre-reclaim must not establish a continuation."
    }
    val invalidIndices = commits.indices.filter { commits[it] is Continuation.Invalid }
    require(invalidIndices.size == 1) {
        "Manual compaction pre-reclaim batch must contain exactly one Continuation.Invalid part, found ${invalidIndices.size}."
    }
    val partIndex = invalidIndices.single()
    require(isManualCompactionPreReclaimCommit(commits[partIndex])) {
        "Manual compaction pre-reclaim part must use reason '$CompactionDetachInvalidationReason'."
    }
    return mapOf(partIndex to source.sourceEventId)
}
