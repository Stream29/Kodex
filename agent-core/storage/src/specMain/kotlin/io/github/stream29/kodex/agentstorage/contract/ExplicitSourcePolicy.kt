package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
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

    /** The primary failure source was already committed on a `Completed.Failure` row at [commitIndex]. */
    public data class AlreadyCommitted(
        override val commitIndex: Long,
        override val ackableSourceEventIds: Set<String>,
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
    ) : FailureBatchReceipt {
        init {
            require(commitIndex > 0L) { "commitIndex must be positive: $commitIndex." }
            require(commits.isNotEmpty()) { "Written failure batch must not be empty." }
        }
    }
}
