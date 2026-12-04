package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTextTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.isBuiltinSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.readLegacySetCwdTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.readSetCwdRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.env.workspace.qualifiedCwdOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Rebuild only built-in set_cwd items from an immutable registration snapshot. */
internal class ModelHistoryProjection(private val environmentNames: Map<String, String>) {
    fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for (commit in commits) appendCommit(commit)
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendCommit(commit: AgentCommit) {
        when (commit) {
            is StableContextCompaction -> {
                for (retained: AgentCommit in commit.retainedItems) appendCommit(retained)
                add(ResponseItem.Compaction(id = commit.id, encryptedContent = commit.encryptedContent))
            }
            is StableJsonTool -> addAll(projectJsonTool(commit))
            is StableTextTool -> {
                if (isBuiltinSetCwd(commit.name, commit.namespace)) {
                    val target = readLegacySetCwdTarget(commit.arguments).label()
                    add(summary(
                        "Outcome not confirmed; read the current workspace rather than replaying this call.",
                        target?.let { "Requested cwd: $it." },
                    ))
                } else addAll(commit.toResponseHistoryItems())
            }
            is StableInvalidToolCall -> {
                val builtin = when (val invocation = commit.invocation) {
                    is InvalidToolInvocation.Function -> isBuiltinSetCwd(invocation.name, invocation.namespace)
                    is InvalidToolInvocation.Custom -> isBuiltinSetCwd(invocation.name, invocation.namespace)
                }
                if (builtin) add(summary(SetCwdFailure.InvalidSyntax.description))
                else addAll(commit.toResponseHistoryItems())
            }
            else -> addAll(commit.toResponseHistoryItems())
        }
    }

    private fun projectJsonTool(tool: StableJsonTool): List<ResponseItem.HistoryItem> {
        val record = tool.readSetCwdRecord() ?: return tool.toResponseHistoryItems()
        val requested = record.target.label()
        val cwd = record.updated.label()
        val previous = record.previous.label()
        if (record.legacy || requested == null) {
            // Legacy calls cannot be reconstituted as valid invocations of today's tool.
            // Missing labels also must not be filled with an ID, raw path, or current binding.
            return listOf(summary(
                when (tool.success) {
                    true -> cwd?.let { "Changed working directory to $it." }
                        ?: "Changed working directory; its qualified cwd is unavailable."
                    false -> record.failure?.description ?: "Working directory change failed."
                    null -> "Workspace change outcome unavailable."
                },
                previous?.let { "Previous cwd: $it." },
                requested?.let { "Requested cwd: $it." },
                if (tool.success == true && previous == null) "Previous cwd is unavailable." else null,
            ))
        }

        val output = buildJsonObject {
            if (tool.success == true) {
                cwd?.let { put("cwd", it) }
                previous?.let { put("previous_cwd", it) }
                val unavailable = listOfNotNull(
                    if (cwd == null) "Committed cwd is unavailable." else null,
                    if (previous == null) "Previous cwd is unavailable." else null,
                )
                if (unavailable.isNotEmpty()) put("notice", unavailable.joinToString(" "))
            } else {
                put("error", record.failure?.description ?: "Workspace change outcome unavailable.")
            }
        }
        return tool.copy(
            arguments = buildJsonObject { put("cwd", requested) },
            result = output,
        ).toResponseHistoryItems()
    }

    private fun SetCwdWorkspace?.label(): String? =
        this?.let { qualifiedCwdOrNull(environmentNames[it.environmentId], it.path) }

    private fun summary(vararg parts: String?): ResponseItem.Message = ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText("set_cwd history: ${parts.filterNotNull().joinToString(" ")}")),
    )
}
