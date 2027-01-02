package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.ContentItem

internal fun List<AgentCommit>.renderHandoffs(agentId: AgentId?, revertClock: Long): List<AgentCommit> = map { commit ->
    val artifact = (commit as? CompactionPoint)?.artifact
    if (commit is CompactionPoint && artifact is CompactionPoint.Handoff) {
        val resolvedAgentId = agentId
            ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
        commit.copy(artifact = CompactionPoint.Summary(artifact.render(resolvedAgentId, revertClock)))
    } else {
        commit
    }
}

/** Remote projection of closed history only. Filtering invalidates local slot coordinates. */
internal fun List<AgentCommit>.withoutStructuredProgress(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is IndexEvent.NoSteer.ProgressNote -> null
        is CompactionPoint -> commit.copy(
            retainedItems = commit.retainedItems.filterNot { it is IndexEvent.NoSteer.ProgressNote },
            active = commit.active.filterNot { it is IndexEvent.NoSteer.ProgressNote },
            windowState = CompactionWindowState(v = 1, privateBinding = commit.windowState.privateBinding),
        )
        else -> commit
    }
}

internal fun buildDeterministicPlaintextSummary(commits: List<AgentCommit>): String {
    if (commits.isEmpty()) return "Previous conversation history was compacted."
    val lines = mutableListOf<String>()
    val flattened = commits.flatMap { commit ->
        if (commit is CompactionPoint) listOf(commit) + commit.active else listOf(commit)
    }
    for (commit in flattened.filter {
        (it is CompactionPoint && it.artifact is CompactionPoint.Summary) ||
            it is StableUserMessage || it is AssistantMessage || it is StableAcpToolCall
    }.takeLast(40)) {
        when (commit) {
            is CompactionPoint -> {
                val summary = (commit.artifact as? CompactionPoint.Summary)?.summary.orEmpty()
                if (summary.isNotBlank()) lines += "Prior summary:\n${summary.take(1500)}"
            }
            is StableUserMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.InputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "User: ${text.take(600)}"
            }
            is AssistantMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.OutputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "Assistant: ${text.take(800)}"
            }
            is StableAcpToolCall -> {
                val detail = commit.summary?.take(200) ?: commit.status
                lines += "Tool [${commit.title}]: $detail"
            }
            else -> Unit
        }
    }
    return if (lines.isEmpty()) {
        "Previous conversation history was compacted."
    } else {
        lines.joinToString("\n\n").take(8_000)
    }
}
