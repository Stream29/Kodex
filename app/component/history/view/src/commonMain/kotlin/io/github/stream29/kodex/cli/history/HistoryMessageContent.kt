package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.item.HistoryMessageEvent
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CancellationException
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
        val event = model.message
        val creation = if (event is HistoryMessageEvent.SubagentCompleted) {
            produceState<Result<IndexedAgentCommit?>?>(null, model, event) {
                value = try {
                    Result.success(model.readSubagentCreation())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }.value
        } else null
        val child = creation?.getOrNull()
        HistoryMessageContentInternal(
            event, { text, role -> heading(text, model.elapsed, role) }, body, assistantBody, renderer,
            model.index.takeIf { event is HistoryMessageEvent.SubagentCreated } ?: child?.commitIndex,
            (child?.commit as? IndexEvent.NoSteer.SubagentCreated)?.childName,
            model.elapsed,
            model.rowKey,
        )
        creation?.exceptionOrNull()?.let {
            renderer.Error("Could not load subagent creation: ${HistoryReadFailure(it).message}")
        }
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
    creationIndex: Long?,
    childName: String?,
    elapsed: Duration?,
) {
    HistoryMessageContentInternal(
        event = event,
        heading = { text, _ -> heading(text) },
        body = body,
        assistantBody = assistantBody,
        renderer = renderer,
        creationIndex = creationIndex,
        childName = childName,
        elapsed = elapsed,
    )
}

@Composable
internal fun HistoryMessageContentInternal(
    event: HistoryMessageEvent,
    heading: @Composable (String, HistoryHeadingRole) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryContentRenderer?,
    creationIndex: Long?,
    childName: String?,
    elapsed: Duration?,
    rowKey: HistoryRowKey? = null,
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
            is HistoryMessageEvent.SubagentCreated -> {
                val commit = event.commit
                val title = subagentCardTitle(commit.childAgentId, commit.childName, completed = false)
                if (renderer == null) heading(title, HistoryHeadingRole.Default)
                else renderer.SubagentCard(
                    title, false, commit.prompt.takeIf(String::isNotBlank), commit, elapsed,
                    rowKey?.let { renderer.subagentNavigation(commit.childAgentId, it) }
                        ?: renderer.subagentNavigation(commit.childAgentId, creationIndex),
                )
            }
            is HistoryMessageEvent.SubagentCompleted -> {
                val commit = event.commit
                val failed = commit.outcome == AgentCompletionOutcome.Failure
                val title = if (failed) "Subagent ${subagentIdentity(commit.childAgentId, childName)} failed"
                    else subagentCardTitle(commit.childAgentId, childName, completed = true)
                if (renderer == null) heading(title, HistoryHeadingRole.Default)
                else renderer.SubagentCard(
                    title, true, null, commit, elapsed,
                    rowKey?.let { renderer.subagentNavigation(commit.childAgentId, it) }
                        ?: renderer.subagentNavigation(commit.childAgentId, creationIndex),
                )
                if (failed) commit.errorMessage?.let { message ->
                    if (renderer == null) body(message, false) else renderer.RecordedError(message, HistoryTextStyle.Normal)
                }
            }
            is HistoryMessageEvent.SubagentAsk -> {
                val commit = event.commit
                heading("Question from subagent #${commit.childAgentId.value}", HistoryHeadingRole.Default)
                body(commit.notice, false)
            }
        }
    }
}

public actual fun StableUserMessage.subagentHistoryTitle(): String? =
    if (authorAgentId == null && authorName == null) null
    else "Subagent ${subagentIdentity(authorAgentId, authorName)}".trimEnd()

public actual fun subagentCardTitle(child: AgentId, name: String?, completed: Boolean): String =
    "Subagent ${subagentIdentity(child, name)} ${if (completed) "completed" else "created"}"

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

@Composable
public actual fun rememberSubagentHistoryNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Long?,
    enter: (index: Long, generation: Long, revision: Long) -> Unit,
): (() -> Unit)? = rememberSubagentHistoryRowNavigation(owner, child, creationIndex) { index, _, generation, revision ->
    enter(index, generation, revision)
}

@Composable
public actual fun rememberSubagentHistoryRowNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Long?,
    enter: (index: Long, partIndex: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)? {
    val displayed by owner.window.collectAsState()
    val index = creationIndex ?: displayed.entries.lastOrNull { it.createdChildAgentId == child }?.index ?: return null
    val latestEnter = rememberUpdatedState(enter)
    return remember(owner, child, index) {
        {
            val window = owner.window.value
            val row = window.entriesAt(index).firstOrNull { it.createdChildAgentId == child }
            if (owner.isActive && row != null && owner.contains(window.generation, index)) {
                latestEnter.value(index, row.partIndex, window.generation, window.revision)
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
