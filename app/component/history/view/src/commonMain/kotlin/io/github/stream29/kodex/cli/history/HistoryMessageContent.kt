package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.agent.contract.HistoryIndexViewModel
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

@Composable
internal fun HistoryMessageRow(
    model: MessageHistoryItemViewModel,
    heading: @Composable (String, elapsed: Duration, role: HistoryHeadingRole) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    turnMarker: @Composable (Duration) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryItemRenderer,
    renderEvent: @Composable (AgentCommit.ConversationMessage, Duration) -> Unit,
) {
    val state by model.state.collectAsState()
    when (val current = state) {
        is MessageHistoryItemState.Failed ->
            renderer.Error("Could not load message: ${current.failure.message}")
        is MessageHistoryItemState.Ready -> UiColumn {
            val event = current.event
            if (event is StableTerminalExitedEvent) {
                key(model) { renderEvent(event, current.elapsed) }
            } else {
                val creation = if (event is StableSubagentCompletedEvent) {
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
                    event, { text, role -> heading(text, current.elapsed, role) }, body, assistantBody, renderer,
                    model.index.takeIf { event is StableSubagentCreatedEvent } ?: child?.index,
                    (child?.commit as? StableSubagentCreatedEvent)?.childName,
                    current.elapsed,
                )
                creation?.exceptionOrNull()?.let {
                    renderer.Error("Could not load subagent creation: ${HistoryReadFailure(it).message}")
                }
            }
            current.turnDuration?.let { turnMarker(it) }
        }
    }
}

@Composable
public actual fun HistoryMessageContent(
    event: AgentCommit.ConversationMessage,
    heading: @Composable (String) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryContentRenderer?,
    creationIndex: Int?,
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
    event: AgentCommit.ConversationMessage,
    heading: @Composable (String, HistoryHeadingRole) -> Unit,
    body: @Composable (String, supporting: Boolean) -> Unit,
    assistantBody: @Composable (String) -> Unit,
    renderer: HistoryContentRenderer?,
    creationIndex: Int?,
    childName: String?,
    elapsed: Duration?,
) {
    UiColumn {
        when (event) {
            is StableUserMessage -> {
                val author = event.subagentHistoryTitle()
                val empty = event.content.none { part ->
                    when (part) {
                        is ContentItem.InputImage -> true
                        is ContentItem.InputText -> part.text.isNotBlank()
                        is ContentItem.OutputText -> part.text.isNotBlank()
                    }
                }
                if (author != null && renderer != null) renderer.SubagentMessage(author) {
                    if (empty) body(EmptyUserHistoryMessage, true)
                    else Message(author, event.content, false, {}, body)
                } else if (empty) {
                    heading(author ?: "User", if (author == null) HistoryHeadingRole.User else HistoryHeadingRole.Default)
                    body(EmptyUserHistoryMessage, true)
                } else Message(
                    author ?: "User", event.content, false,
                    { heading(it, if (author == null) HistoryHeadingRole.User else HistoryHeadingRole.Default) },
                    body,
                )
            }
            is StableAssistantMessage -> if (event.alertKind != null && renderer != null) {
                renderer.Alert("Assistant warning", isError = false) {
                    Message("Assistant", event.content, false, {}, body, assistantBody)
                }
            } else Message(
                "Assistant", event.content, false,
                { heading(it, HistoryHeadingRole.Assistant) },
                body, assistantBody,
            )
            is StableDeveloperMessage -> Message("Developer", event.content, true, { heading(it, HistoryHeadingRole.Default) }, body)
            is StableAgentMessage -> {
                heading("Agent ${event.author} → ${event.recipient}", HistoryHeadingRole.Default)
                event.content.forEach {
                    val text = when (it) {
                        is AgentMessageInputContent.InputText -> it.text
                        is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
                    }
                    if (text.isNotBlank()) body(text, false)
                }
            }
            is StableAskUserEvent -> error("StableAskUserEvent is rendered by RequestUserInputHistoryItemViewModel.")
            is StableScheduleEvent -> {
                heading("Schedule #${event.scheduleId}", HistoryHeadingRole.Default)
                if (event.description.isNotBlank()) body(event.description, false)
            }
            is StableSubagentCreatedEvent -> {
                val title = subagentCardTitle(event.childAgentId, event.childName, completed = false)
                if (renderer == null) heading(title, HistoryHeadingRole.Default)
                else renderer.SubagentCard(
                    title, false, event.prompt.takeIf(String::isNotBlank), event, elapsed,
                    renderer.subagentNavigation(event.childAgentId, creationIndex),
                )
            }
            is StableSubagentCompletedEvent -> {
                val failed = event.outcome == AgentCompletionOutcome.Failure
                val title = if (failed) "Subagent ${subagentIdentity(event.childAgentId, childName)} failed"
                    else subagentCardTitle(event.childAgentId, childName, completed = true)
                if (renderer == null) heading(title, HistoryHeadingRole.Default)
                else renderer.SubagentCard(
                    title, true, null, event, elapsed, renderer.subagentNavigation(event.childAgentId, creationIndex),
                )
                if (failed) event.errorMessage?.let { message ->
                    if (renderer == null) body(message, false) else renderer.RecordedError(message, HistoryTextStyle.Normal)
                }
            }
            is StableTerminalExitedEvent -> {
                heading(event.terminalExitSummary(), HistoryHeadingRole.Default)
                if (event.command.isNotBlank()) body(event.command, false)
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
public actual fun rememberSubagentHistoryNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Int?,
    enter: (index: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)? = rememberSubagentHistoryRowNavigation(owner, child, creationIndex) { index, _, generation, revision ->
    enter(index, generation, revision)
}

@Composable
public actual fun rememberSubagentHistoryRowNavigation(
    owner: HistoryIndexViewModel, child: AgentId, creationIndex: Int?,
    enter: (index: Int, ordinal: Int, generation: Long, revision: Long) -> Unit,
): (() -> Unit)? {
    val displayed by owner.window.collectAsState()
    val index = creationIndex ?: displayed.entries.lastOrNull { it.createdChildAgentId == child }?.index ?: return null
    val scope = rememberCoroutineScope()
    val latestEnter = rememberUpdatedState(enter)
    val request = remember(owner, child, index) { arrayOfNulls<Job>(1) }
    return {
        if (request[0]?.isActive != true) request[0] = scope.launch {
            var window = owner.window.value
            val generation = window.generation
            val revision = window.revision
            withTimeoutOrNull(5_000) {
                while (owner.isActive && window.generation == generation && window.revision == revision) {
                    val row = window.entriesAt(index).firstOrNull { it.createdChildAgentId == child }
                    if (row != null) {
                        if (owner.contains(generation, index)) {
                            latestEnter.value(index, row.ordinal, generation, revision)
                        }
                        break
                    }
                    val oldest = window.entries.firstOrNull()?.index ?: break
                    if (oldest <= index || oldest == 0 || owner.loadFailure.value != null) break
                    owner.onRowVisible(generation, oldest)
                    val next = combine(owner.window, owner.loadFailure) { w, failure -> w to failure }
                        .first { (w, failure) ->
                            w.entries.firstOrNull()?.index != oldest ||
                                w.generation != generation ||
                                w.revision != revision ||
                                failure != null
                        }
                    if (next.second != null) break
                    window = next.first
                }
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
