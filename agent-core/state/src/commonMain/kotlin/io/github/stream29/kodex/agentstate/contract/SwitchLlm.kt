package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnknownWork

private fun AgentCommit.expandForLocalFallback(): List<AgentCommit> = when (this) {
    is CompactionPoint.Repaired -> items.flatMap { it.expandForLocalFallback() }
    is CompactionPoint.Pruned -> items.flatMap { it.expandForLocalFallback() }
    else -> listOf(this)
}

public actual fun repairWindowForLocalFallback(
    window: List<AgentCommit>,
): List<AgentCommit> = window.flatMap { it.expandForLocalFallback() }.mapNotNull { record ->
    if (record !is StableReasoning) return@mapNotNull record
    val item = record.item.copy(encryptedContent = null)
    if (item.summary.isEmpty() && item.content.isNullOrEmpty()) null else StableReasoning(item)
}

public actual fun pruneWindowWithHandoff(
    window: List<AgentCommit>,
    through: HistoryPosition,
): CompactionPoint.Pruned? {
    val expanded = window.flatMap { it.expandForLocalFallback() }
    val repaired = repairWindowForLocalFallback(expanded)
    var removedContent = repaired != expanded
    val prunedItems = buildList {
        for (record in repaired) {
            when (record) {
                is AgentCommit.CompletedTool, is UnknownWork -> removedContent = true
                is CompactionPoint.Native -> {
                    removedContent = true
                    addAll(record.retainedItems)
                }
                is CompactionPoint.Handoff -> {
                    // Strip prior Handoff pointers to prevent accumulation, keeping any retained items.
                    addAll(record.retainedItems)
                }
                else -> add(record)
            }
        }
    }
    if (!removedContent || prunedItems.isEmpty()) return null
    return CompactionPoint.Pruned(prunedItems + CompactionPoint.Handoff(through.commitIndex, through.partIndex))
}

public actual fun pureHandoffCheckpoint(
    through: HistoryPosition,
    retainedItems: List<CompactionRetainedItem>,
): CompactionPoint.Handoff = CompactionPoint.Handoff(through.commitIndex, through.partIndex, retainedItems)

public actual fun List<CompactionRetainedItem>.essentialHandoffRetainedItems(): List<CompactionRetainedItem> =
    filter { item ->
        when (item) {
            is IndexEvent.NoSteer.ProgressNote -> !item.systemNotice
            is IndexEvent.NoSteer.PlanUpdate -> true
            is StablePlanUpdate -> item.result == StablePlanUpdateResult.Success
            else -> false
        }
    }

public actual fun SwitchCodec.switchCommits(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    resume: Boolean,
    retainedItems: List<CompactionRetainedItem>,
): List<AgentCommit> = buildList {
    add(target)
    val acp = target.runner is AgentRunnerSettings.Acp
    val reuse = continuation != null && continuation !is Continuation.Invalid &&
        (!acp || source.cwd == target.cwd) && canReuseContinuation(source, continuation, target)
    if (!reuse) {
        if (!acp && !canReplay(window, target)) {
            val expanded = window.flatMap { it.expandForLocalFallback() }
            val repaired = repairWindowForLocalFallback(expanded)
            if (repaired != expanded && canReplay(repaired, target)) {
                add(CompactionPoint.Repaired(repaired))
            } else {
                val pruned = pruneWindowWithHandoff(expanded, through)
                if (pruned != null && canReplay(listOf(pruned), target)) {
                    add(pruned)
                } else {
                    add(pureHandoffCheckpoint(through, retainedItems))
                }
            }
        }
        add(Continuation.Invalid("switch_llm", if (acp) (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex else null))
    }
    if (resume) add(Resume())
}
