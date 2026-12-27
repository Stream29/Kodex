package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation

internal class FrozenSwitchWindow(
    public val storage: KodexAgentStorage,
    public val frontier: MainTrackFrontier,
    public val replayThrough: Long,
    public val through: HistoryPosition,
    public val rows: List<IndexedAgentCommit>,
    public val continuation: IndexedContinuation<Continuation>?,
    public val settled: List<AgentCommit.CompletedTool>,
    public val prefixSource: AgentContextPrefixSource?,
    public val resume: Boolean = true,
) {
    // Only a non-empty settlement pins the exact replay head under the append lock.
    // Part zero clears pending tools; the results occupy parts 1..n before settings.
    val handoffThrough: HistoryPosition = if (settled.isEmpty()) through else {
        check(replayThrough < Long.MAX_VALUE) { "Agent storage index is exhausted." }
        HistoryPosition(replayThrough + 1L, settled.size)
    }
}

/** Provider-local compatibility and context fit checks. No request or model call is made. */
internal interface SwitchCodec {
    suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec = this

    suspend fun revalidate() {}

    fun replacement(
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = defaultReplacement(window, through, target, retainedItems)

    fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean

    fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean

    fun preparedPlanOrNull(): SwitchWindowPlan? = null
}

/** Resolve a single switch window decision. Prepared codecs return their precomputed decision directly. */
internal fun SwitchCodec.switchPlan(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    continuationValidAfterSettlement: Boolean = true,
): SwitchWindowPlan {
    preparedPlanOrNull()?.let { return it }
    val reuse = continuation != null && continuationValidAfterSettlement &&
        canReuseContinuation(source, continuation, target)
    if (reuse) return SwitchWindowPlan(SwitchWindowMode.ReuseContinuation, through)
    if (canReplay(window, target)) return SwitchWindowPlan(SwitchWindowMode.ReplayWindow, through)
    return SwitchWindowPlan(
        mode = SwitchWindowMode.ReplaceWindow,
        boundary = through,
        checkpoint = replacement(window, through, target, retainedItems),
    )
}

internal enum class SwitchWindowMode {
    ReuseContinuation,
    ReplayWindow,
    ReplaceWindow,
}

internal sealed interface SwitchProgressEvidence {
    /** A legal first request exists for the known goal (zero-step or verified finite read-back). */
    public data class Progressable(public val detail: String) : SwitchProgressEvidence

    /** Evidence (goal, prefix, history expansion, or capability) is insufficient to prove progressability. */
    public data class Unknown(public val gap: String) : SwitchProgressEvidence

    /** No evaluated legal request can satisfy the target constraints or dispatch requirements. */
    public data class Blocked(public val gap: String) : SwitchProgressEvidence
}

internal data class SwitchWindowPlan(
    public val mode: SwitchWindowMode,
    public val boundary: HistoryPosition,
    public val checkpoint: CompactionPoint? = null,
    public val progressEvidence: SwitchProgressEvidence = SwitchProgressEvidence.Unknown("Progressability not evaluated."),
) {
    fun buildCommits(
        target: KodexAgentSettings,
        continuation: Continuation?,
        resume: Boolean,
    ): List<AgentCommit> {
        val reuse = mode == SwitchWindowMode.ReuseContinuation
        return buildList {
            add(target)
            if (!reuse) {
                if (mode == SwitchWindowMode.ReplaceWindow) checkpoint?.let(::add)
                if (continuation != null) {
                    add(Continuation.Invalid(SwitchLlmInvalidationReason, (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex))
                }
            }
            if (resume) add(Resume())
        }
    }

    fun withInvalidatedContinuation(boundary: HistoryPosition = this.boundary): SwitchWindowPlan =
        if (mode != SwitchWindowMode.ReuseContinuation) this
        else copy(mode = SwitchWindowMode.ReplaceWindow, boundary = boundary, checkpoint = null)
}

internal data class SwitchCommitPlan(
    public val commits: List<AgentCommit>,
    public val continuationReused: Boolean,
)

/** The caller supplies the active cursor from the frozen frontier, excluding invalid and legacy records. */
internal fun SwitchCodec.switchCommits(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    resume: Boolean,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    continuationValidAfterSettlement: Boolean = true,
): SwitchCommitPlan {
    val plan = switchPlan(source, target, window, through, continuation, retainedItems, continuationValidAfterSettlement)
    return SwitchCommitPlan(
        commits = plan.buildCommits(target, continuation, resume),
        continuationReused = plan.mode == SwitchWindowMode.ReuseContinuation,
    )
}

private fun SwitchCodec.defaultReplacement(
    window: List<AgentCommit>,
    through: HistoryPosition,
    target: KodexAgentSettings,
    retainedItems: List<CompactionRetainedItem>,
): CompactionPoint {
    val repaired = LocalWindow(window)
    if (repaired.changed && !repaired.items.containsNativeCompaction()) {
        val candidate = CompactionPoint.Repaired(repaired.items)
        if (canReplay(listOf(candidate), target)) return candidate
    }
    return repaired.prune(through)?.takeIf { canReplay(listOf(it), target) }
        ?: pureHandoffCheckpoint(through, retainedItems)
}

internal fun repairWindowForLocalFallback(window: List<AgentCommit>): List<AgentCommit> = LocalWindow(window).items

internal fun pureHandoffCheckpoint(
    through: HistoryPosition,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
): CompactionPoint.Handoff = CompactionPoint.Handoff(through.commitIndex, through.partIndex, retainedItems)

internal class LocalWindow(window: List<AgentCommit>) {
    var changed = false
        private set
    val items = buildList<AgentCommit> {
        fun expand(record: AgentCommit) {
            when (record) {
                is CompactionPoint.Repaired -> record.items.forEach(::expand)
                is CompactionPoint.Pruned -> record.items.forEach(::expand)
                is CompactionPoint.Summary -> add(record.copy(retainedItems = record.retainedItems.map { it.checkpointItem() }))
                is CompactionPoint.Native -> add(record.copy(retainedItems = record.retainedItems.map { it.checkpointItem() }))
                is CompactionPoint.Handoff -> add(record.copy(retainedItems = record.retainedItems.map { it.checkpointItem() }))
                is CompactionRetainedItem -> add(record.checkpointItem())
                is StableReasoning -> {
                    val item = record.item
                    val readable = item.summary.isNotEmpty() || !item.content.isNullOrEmpty()
                    if (!readable || item.encryptedContent != null) changed = true
                    if (readable) add(StableReasoning(item.copy(encryptedContent = null)))
                }
                else -> add(record)
            }
        }
        window.forEach(::expand)
    }

    fun prune(through: HistoryPosition): CompactionPoint.Pruned? {
        var removed = changed
        val pruned = buildList {
            for (record in items) when (record) {
                is AgentCommit.CompletedTool, is UnknownWork -> removed = true
                is CompactionPoint.Native -> {
                    removed = true
                    addAll(record.retainedItems)
                }
                is CompactionPoint.Handoff -> addAll(record.retainedItems)
                else -> add(record)
            }
        }
        if (!removed || pruned.isEmpty()) return null
        return CompactionPoint.Pruned(pruned + pureHandoffCheckpoint(through))
    }
}
