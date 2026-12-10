package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitTrack
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.isBuiltinSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.env.workspace.qualifiedCwdOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Projects the semantic state track into Responses history. Continuation, pending
 * records and observations are not model input.
 *
 * - Rebuilds `StableSetCwd` labels from the immutable [environmentNames] registration snapshot.
 * - Filters `StableReasoning` items that lack valid encrypted content (e.g., ACP thought blocks).
 * - Projects `StableAcpToolCall` as readable title + summary text only (no raw protocol payloads).
 */
internal class ModelHistoryProjection(
    private val environmentNames: Map<String, String>,
    private val includeEncryptedReasoning: Boolean = true,
    private val includeNativeCompaction: Boolean = true,
) {
    fun project(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for (commit in commits) appendCommit(commit)
    }

    private fun MutableList<ResponseItem.HistoryItem>.appendCommit(commit: AgentCommit) {
        if (commit.commitType.track != AgentCommitTrack.State) return
        when (commit) {
            is StableContextCompaction -> {
                for (retained: AgentCommit in commit.retainedItems) appendCommit(retained)
                if (includeNativeCompaction) {
                    add(ResponseItem.Compaction(id = commit.id, encryptedContent = commit.encryptedContent))
                }
            }
            is StableSummaryCompaction -> {
                for (retained: AgentCommit in commit.retainedItems) appendCommit(retained)
                if (commit.summary.isNotBlank()) {
                    add(
                        ResponseItem.Message(
                            role = MessageRole.User,
                            content = listOf(ContentItem.InputText("[Context Summary]\n${commit.summary}")),
                        ),
                    )
                }
            }
            is StableReasoning -> {
                // Filter out reasoning items without encrypted content (e.g., ACP thoughts or cross-provider reasoning).
                if (includeEncryptedReasoning && !commit.item.encryptedContent.isNullOrBlank()) {
                    add(commit.item)
                }
            }
            is StableSetCwd -> addAll(projectSetCwd(commit))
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

    private fun projectSetCwd(tool: StableSetCwd): List<ResponseItem.HistoryItem> {
        val requested = tool.target.label()
        val outcome = tool.result
        val cwd = (outcome as? StableSetCwdResult.Success)?.updated.label()
        val previous = (outcome as? StableSetCwdResult.Success)?.previous.label()
        if (tool.legacy || requested == null) {
            return listOf(
                summary(
                    when (outcome) {
                        is StableSetCwdResult.Success ->
                            cwd?.let { "Changed working directory to $it." }
                                ?: "Changed working directory; its qualified cwd is unavailable."
                        is StableSetCwdResult.Failure ->
                            outcome.failure?.description ?: outcome.message ?: "Working directory change failed."
                    },
                    previous?.let { "Previous cwd: $it." },
                    requested?.let { "Requested cwd: $it." },
                    if (outcome is StableSetCwdResult.Success && previous == null) "Previous cwd is unavailable." else null,
                ),
            )
        }

        val output = buildJsonObject {
            when (outcome) {
                is StableSetCwdResult.Success -> {
                    cwd?.let { put("cwd", it) }
                    previous?.let { put("previous_cwd", it) }
                    val unavailable = listOfNotNull(
                        if (cwd == null) "Committed cwd is unavailable." else null,
                        if (previous == null) "Previous cwd is unavailable." else null,
                    )
                    if (unavailable.isNotEmpty()) put("notice", unavailable.joinToString(" "))
                }
                is StableSetCwdResult.Failure -> {
                    put("error", outcome.failure?.description ?: outcome.message ?: "Workspace change outcome unavailable.")
                }
            }
        }
        val argsJson = Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject { put("cwd", requested) },
        )
        val outJson = Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), output)
        return listOf(
            ResponseItem.FunctionCall(
                id = tool.itemId,
                callId = tool.callId,
                name = "set_cwd",
                arguments = argsJson,
            ),
            ResponseItem.FunctionCallOutput(
                callId = tool.callId,
                output = FunctionCallOutputPayload.fromText(outJson)
                    .copy(success = outcome is StableSetCwdResult.Success),
            ),
        )
    }

    private fun SetCwdWorkspace?.label(): String? =
        this?.let { qualifiedCwdOrNull(environmentNames[it.environmentId], it.path) }

    private fun summary(vararg parts: String?): ResponseItem.Message = ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText("set_cwd history: ${parts.filterNotNull().joinToString(" ")}")),
    )
}

/**
 * Estimates the visible model input from the same prefix, history, instructions and tools
 * as the ordinary request. Opaque ciphertext and image URLs are transport bytes, not text
 * tokens; their decoded provider-side costs aren't known locally.
 */
internal fun estimateResponsesInputTokens(
    input: List<ResponseItem.HistoryItem>,
    instructions: String,
    tools: List<ToolSpec>,
): Long {
    fun tokens(text: String): Long = (text.length.toLong() + 3L) / 4L
    return tokens(instructions) + tools.sumOf { tokens(Json.encodeToString(ToolSpec.serializer(), it)) } +
        input.sumOf { item ->
            1L + when (item) {
                is ResponseItem.Message -> item.content.sumOf { content ->
                    when (content) {
                        is ContentItem.InputText -> tokens(content.text)
                        is ContentItem.OutputText -> tokens(content.text)
                        is ContentItem.InputImage -> 0L
                    }
                }
                is ResponseItem.Compaction -> 0L
                is ResponseItem.Reasoning -> tokens(item.copy(encryptedContent = null).toString())
                else -> tokens(item.toString())
            }
        }
}
