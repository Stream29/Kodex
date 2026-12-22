package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlin.time.Duration

@Composable
internal fun HistoryMessageRow(
    model: MessageHistoryItemViewModel,
    heading: @Composable (String, elapsed: Duration, role: HistoryHeadingRole) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    turnMarker: @Composable (Duration) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryItemRenderer,
) {
    UiColumn {
        HistoryMessageContentInternal(
            model.message, { text, role -> heading(text, model.elapsed, role) }, body, assistantBody, renderer,
        )
        model.turnDuration?.let { turnMarker(it) }
    }
}

@Composable
public actual fun HistoryMessageContent(
    event: HistoryMessageEvent,
    heading: @Composable (String) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryContentRenderer?,
) {
    HistoryMessageContentInternal(
        event = event,
        heading = { text, _ -> heading(text) },
        body = body,
        assistantBody = assistantBody,
        renderer = renderer,
    )
}

@Composable
internal fun HistoryMessageContentInternal(
    event: HistoryMessageEvent,
    heading: @Composable (String, HistoryHeadingRole) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryContentRenderer?,
) {
    UiColumn {
        when (event) {
            is HistoryMessageEvent.User -> {
                val commit = event.commit
                val author = commit.subagentHistoryTitle()
                val empty = commit.content.none { part ->
                    when (part) {
                        is ContentItem.InputImage -> true
                        is ContentItem.InputText -> part.text.isNotBlank()
                        is ContentItem.OutputText -> part.text.isNotBlank()
                    }
                }
                if (author != null && renderer != null) renderer.SubagentMessage(author) {
                    if (empty) body(EmptyUserHistoryMessage, true)
                    else Message(author, commit.content, false, {}, body)
                } else if (empty) {
                    heading(author ?: "User", if (author == null) HistoryHeadingRole.User else HistoryHeadingRole.Default)
                    body(EmptyUserHistoryMessage, true)
                } else Message(
                    author ?: "User", commit.content, false,
                    { heading(it, if (author == null) HistoryHeadingRole.User else HistoryHeadingRole.Default) },
                    body,
                )
            }
            is HistoryMessageEvent.Assistant -> {
                val commit = event.commit
                if (commit.alertKind != null && renderer != null) {
                    renderer.Alert("Assistant warning", isError = false) {
                        Message("Assistant", commit.content, false, {}, body, assistantBody)
                    }
                } else Message(
                    "Assistant", commit.content, false,
                    { heading(it, HistoryHeadingRole.Assistant) },
                    body, assistantBody,
                )
            }
            is HistoryMessageEvent.Developer -> Message(
                "Developer", event.commit.content, true, { heading(it, HistoryHeadingRole.Default) }, body,
            )
            is HistoryMessageEvent.Agent -> {
                val commit = event.commit
                heading("Agent ${commit.author} → ${commit.recipient}", HistoryHeadingRole.Default)
                commit.content.forEach {
                    val text = when (it) {
                        is AgentMessageInputContent.InputText -> it.text
                        is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
                    }
                    if (text.isNotBlank()) body(text, false)
                }
            }
            is HistoryMessageEvent.Schedule -> {
                val commit = event.commit
                heading("Schedule #${commit.scheduleId}", HistoryHeadingRole.Default)
                if (commit.description.isNotBlank() && commit.description != commit.promptText) body(commit.description, true)
                if (commit.promptText.isNotBlank()) body(commit.promptText, false)
            }
        }
    }
}

@Composable
internal fun SubagentEventContent(
    commit: SubagentHistoryCommit,
    renderer: HistoryContentRenderer,
    elapsed: Duration?,
    rowKey: HistoryRowKey? = null,
    completionName: String? = null,
) {
    UiColumn {
        val child = commit.childAgentId
        val onOpen = rowKey?.let { renderer.subagentNavigation(child, it) }
        when (commit) {
            is IndexEvent.NoSteer.SubagentCreated -> renderer.SubagentEvent(
                kind = HistorySubagentEventKind.Created,
                agentId = child,
                agentName = commit.childName,
                prompt = commit.prompt.takeIf(String::isNotBlank),
                expansionKey = rowKey ?: commit,
                elapsed = elapsed,
                onOpen = onOpen,
            )
            is StableSubagentCompletedEvent -> {
                val failed = commit.outcome == AgentCompletionOutcome.Failure
                renderer.SubagentEvent(
                    kind = if (failed) HistorySubagentEventKind.Failed else HistorySubagentEventKind.Completed,
                    agentId = child,
                    agentName = completionName,
                    prompt = null,
                    expansionKey = rowKey ?: commit,
                    elapsed = elapsed,
                    onOpen = onOpen,
                )
                if (failed) commit.errorMessage?.let { renderer.RecordedError(it, HistoryTextStyle.Normal) }
            }
            is StableSubagentAskEvent -> {
                renderer.SubagentEvent(
                    kind = HistorySubagentEventKind.Ask,
                    agentId = child,
                    agentName = null,
                    prompt = null,
                    expansionKey = rowKey ?: commit,
                    elapsed = elapsed,
                    onOpen = onOpen,
                )
                renderer.Text(commit.notice, HistoryTextStyle.Normal)
            }
        }
    }
}

public actual fun StableUserMessage.subagentHistoryTitle(): String? =
    if (authorAgentId == null && authorName == null) null
    else "Subagent ${subagentIdentity(authorAgentId, authorName)}".trimEnd()

@Composable
public actual fun rememberMainHistorySubagentNavigation(
    history: AgentHistoryViewModel,
    child: AgentId,
    rowKey: HistoryRowKey,
    enter: (generation: Long, rowKey: HistoryRowKey, child: AgentId) -> Unit,
): (() -> Unit)? {
    val generation = history.historyItems.collectAsState().value.generation
    val latestEnter = rememberUpdatedState(enter)
    return remember(history, child, rowKey, generation) {
        {
            if (history.containsSubagent(generation, rowKey, child)) {
                latestEnter.value(generation, rowKey, child)
            }
        }
    }
}

private fun subagentIdentity(id: AgentId?, name: String?): String {
    val label = name?.takeIf(String::isNotBlank)
    return when {
        label != null && id != null -> "$label (#$id)"
        label != null -> label
        id != null -> "#$id"
        else -> "Unknown agent"
    }
}

@Composable
private fun Message(
    label: String,
    content: List<ContentItem>,
    supporting: Boolean,
    heading: @Composable (String) -> Unit,
    body: @Composable (String, Boolean) -> Unit,
    assistantBody: (@Composable (String) -> Unit)? = null,
) {
    heading(label)
    content.forEachIndexed { index, part ->
        key(index) {
            val text = when (part) {
                is ContentItem.InputText -> part.text
                is ContentItem.OutputText -> part.text
                is ContentItem.InputImage -> "Image: ${part.imageUrl.safeReference()} ${part.detail?.name?.lowercase() ?: "auto"}"
            }
            if (text.isNotBlank()) {
                if (assistantBody != null && part !is ContentItem.InputImage) assistantBody(text)
                else body(text, supporting)
            }
        }
    }
}

private fun String.safeReference(): String = when {
    startsWith("data:", ignoreCase = true) -> "[inline data, $length characters]"
    length > 160 -> take(157) + "..."
    else -> this
}
