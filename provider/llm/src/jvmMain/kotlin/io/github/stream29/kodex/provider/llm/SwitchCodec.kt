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
)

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
    val reuse = continuation != null && continuationValidAfterSettlement &&
        canReuseContinuation(source, continuation, target)
    val commits = buildList<AgentCommit> {
        add(target)
        if (!reuse) {
            if (!canReplay(window, target)) replacement(window, through, target, retainedItems)?.let { add(it) }
            if (continuation != null) {
                add(Continuation.Invalid(SwitchLlmInvalidationReason, (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex))
            }
        }
        if (resume) add(Resume())
    }
    return SwitchCommitPlan(commits, reuse)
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
