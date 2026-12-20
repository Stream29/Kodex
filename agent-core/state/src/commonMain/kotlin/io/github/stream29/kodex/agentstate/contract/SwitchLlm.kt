package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning

public actual fun SwitchCodec.switchCommits(
    source: KodexAgentSettings,
    target: KodexAgentSettings,
    window: List<AgentCommit>,
    through: HistoryPosition,
    continuation: Continuation?,
    resume: Boolean,
): List<AgentCommit> = buildList {
    add(target)
    val acp = target.runner is AgentRunnerSettings.Acp
    val reuse = continuation != null && continuation !is Continuation.Invalid &&
        (!acp || source.cwd == target.cwd) && canReuseContinuation(source, continuation, target)
    if (!reuse) {
        if (!acp && !canReplay(window, target)) {
            val repaired = window.mapNotNull { record ->
                if (record !is StableReasoning) return@mapNotNull record
                val item = record.item.copy(encryptedContent = null)
                if (item.summary.isEmpty() && item.content.isNullOrEmpty()) null else StableReasoning(item)
            }
            if (repaired != window && canReplay(repaired, target)) {
                add(CompactionPoint.Repaired(repaired))
            } else {
                val pruned = repaired.filterNot { it is AgentCommit.CompletedTool }
                if (pruned.isNotEmpty() && pruned != repaired && canReplay(pruned, target)) {
                    add(CompactionPoint.Pruned(pruned))
                } else {
                    add(CompactionPoint.Handoff(through.commitIndex, through.partIndex))
                }
            }
        }
        add(Continuation.Invalid("switch_llm", if (acp) (continuation as? Continuation.Acp)?.lastDispatchedCommitIndex else null))
    }
    add(if (resume) Resume() else Completed.Success)
}
