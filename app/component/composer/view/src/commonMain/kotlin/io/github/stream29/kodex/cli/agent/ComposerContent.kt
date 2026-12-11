package io.github.stream29.kodex.cli.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.ComposerMode
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerQueueStatus
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
public actual fun ComposerContent(
    viewModel: ComposerViewModel,
    newLineKey: NewLineKey,
    autoFocus: Boolean,
    enabled: Boolean,
    maximumEditorLines: Int,
    frame: @Composable (content: @Composable () -> Unit) -> Unit,
) {
    require(maximumEditorLines > 0)
    val state by viewModel.state.collectAsState()
    if (state.mode == ComposerMode.Closed) return

    val statusLine = composerStatusLine(state)
    val scope = rememberCoroutineScope()

    frame {
        UiColumn {
            statusLine?.let {
                val role = if (state.mode == ComposerMode.Error) UiTextRole.Error else UiTextRole.Supporting
                UiText(it, role, maximumLines = 1)
            }
            key(viewModel, state.ownerId) {
                UiEditor(
                    text = state.text,
                    cursorOffset = state.cursorOffset,
                    revision = state.revision,
                    maximumLines = maximumEditorLines,
                    submitKey = newLineKey.submitKey,
                    autoFocus = autoFocus && state.mode != ComposerMode.RequestInput,
                    enabled = enabled,
                    readOnly = state.submission is ComposerSubmissionState.Submitting,
                    onSubmit = { text, cursor ->
                        composerSubmissionRevision(state.ownerId, text, cursor, viewModel.state.value)?.let { revision ->
                            scope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.submit(revision) }
                        }
                    },
                    onChange = { text, cursor -> viewModel.update(text, cursor) },
                )
            }
        }
    }
}

internal fun composerSubmissionRevision(
    renderedOwner: ComposerOwnerId, text: String, cursor: Int, current: ComposerState,
): Long? = current.revision.takeIf {
    current.submitEnabled && current.ownerId == renderedOwner && current.text == text && current.cursorOffset == cursor
}

public actual fun composerStatusLine(state: ComposerState): String? {
    if (state.mode == ComposerMode.Closed) return null
    val request = state.requestInput
    return when (val status = state.submission) {
        is ComposerSubmissionState.Failed -> status.failure.message.singleLine()
        is ComposerSubmissionState.Submitting -> "Submitting…"
        is ComposerSubmissionState.Accepted, ComposerSubmissionState.Editing -> when {
            request is ComposerRequestInputPresentation.Pending ->
                "Input requested: ${request.title} (${request.questionCount})"
            state.submitEnabled && state.running && state.text.isNotBlank() -> "Submit to steer"
            status is ComposerSubmissionState.Accepted -> when (status.queue) {
                ComposerQueueStatus.Unobserved -> "Input accepted for processing"
                ComposerQueueStatus.Queued -> "Input queued"
                ComposerQueueStatus.OutcomeUnknown -> "Input no longer queued; result unknown"
            }
            else -> null
        }
    }
}

public actual fun pendingSteerPreviewContent(
    pending: List<AgentCommit.Steerable>,
    maximumRows: Int,
): List<String> {
    if (pending.isEmpty() || maximumRows <= 0) return emptyList()
    val header = "Pending steer (${pending.size})"
    if (maximumRows == 1) return listOf(header)
    val detailCapacity = maximumRows - 1
    val visibleCount =
        if (pending.size > detailCapacity && detailCapacity > 1) detailCapacity - 1 else detailCapacity
    return buildList {
        add(header)
        pending.take(visibleCount).forEach { steer ->
            add("  ↳ " + steer.previewText())
        }
        if (pending.size > visibleCount && detailCapacity > 1) {
            add("  … ${pending.size - visibleCount} more")
        }
    }
}

private fun AgentCommit.Steerable.previewText(): String = when (this) {
    is StableUserMessage -> content.previewContentText()
    is StableAssistantMessage -> "Assistant: ${content.previewContentText()}"
    is StableDeveloperMessage -> "Developer: ${content.previewContentText()}"
    is StableAgentMessage -> "$author → $recipient: ${content.previewAgentMessageText()}"
    is StableAskUserEvent -> "Answer for ask #$askId"
    is StableScheduleEvent -> "Schedule #$scheduleId: ${description.singleLine()}"
    is StableSubagentCompletedEvent -> notice
    is StableTerminalExitedEvent -> {
        val id = terminalId?.value ?: "#$sessionId"
        val outcome = when (status) {
            StableTerminalExitedEvent.Status.Exited -> exitCode?.let { "exited with code $it" }
                ?: "exited (exit code unknown)"
            StableTerminalExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
        }
        "Terminal $id ($name) $outcome: ${command.singleLine()}"
    }
}.ifBlank { "[empty message]" }

private fun List<ContentItem>.previewContentText(): String =
    joinToString(" ") { part ->
        when (part) {
            is ContentItem.InputText -> part.text.singleLine()
            is ContentItem.OutputText -> part.text.singleLine()
            is ContentItem.InputImage -> "[image]"
        }
    }.trim()

private fun List<AgentMessageInputContent>.previewAgentMessageText(): String =
    joinToString(" ") { part ->
        when (part) {
            is AgentMessageInputContent.InputText -> part.text.singleLine()
            is AgentMessageInputContent.EncryptedContent -> "[encrypted content]"
        }
    }.trim()

private fun String.singleLine(): String =
    lineSequence().joinToString(" ") { line -> line.trim() }.trim()
