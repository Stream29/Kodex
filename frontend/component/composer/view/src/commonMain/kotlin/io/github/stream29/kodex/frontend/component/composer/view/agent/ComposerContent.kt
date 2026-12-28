package io.github.stream29.kodex.frontend.component.composer.view.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerSubmissionState
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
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
    if (state.lifecycle == ComposerLifecycle.Closed) return

    val statusLine = composerStatusLine(state)
    val scope = rememberCoroutineScope()

    frame {
        UiColumn {
            statusLine?.let {
                UiText(it, UiTextRole.Error, maximumLines = 1)
            }
            key(viewModel, state.ownerId) {
                UiEditor(
                    text = state.text,
                    cursorOffset = state.cursorOffset,
                    revision = state.revision,
                    maximumLines = maximumEditorLines,
                    submitKey = newLineKey.submitKey,
                    autoFocus = autoFocus,
                    enabled = enabled,
                    readOnly = state.submission is ComposerSubmissionState.Submitting,
                    isReadOnly = { viewModel.state.value.submission is ComposerSubmissionState.Submitting },
                    onSubmit = { text, cursor ->
                        if (enabled) {
                            composerSubmissionRevision(state.ownerId, text, cursor, viewModel.state.value)?.let { revision ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.submit(revision) }
                            }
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
    current.lifecycle == ComposerLifecycle.Open && current.submitEnabled && text.isNotBlank() &&
        current.submission !is ComposerSubmissionState.Submitting &&
        current.ownerId == renderedOwner && current.text == text && current.cursorOffset == cursor
}

public actual fun composerStatusLine(state: ComposerState): String? =
    (state.submission as? ComposerSubmissionState.Failed)?.failure?.message
        ?.takeIf { state.lifecycle == ComposerLifecycle.Open }

public actual fun pendingSteerPreviewContent(
    pending: List<AgentCommit.Steerable>,
    maximumRows: Int,
): List<String> {
    if (pending.isEmpty() || maximumRows <= 0) return emptyList()
    val header = "Pending steer (${pending.size})"
    if (maximumRows == 1) return listOf(header)
    val detailCapacity = maximumRows - 1
    val showMore = pending.size > detailCapacity && detailCapacity > 1
    val visibleCount = if (showMore) detailCapacity - 1 else detailCapacity
    return buildList {
        add(header)
        pending.take(visibleCount).forEach { steer ->
            add("  ↳ " + steer.previewText())
        }
        if (showMore) {
            add("  … ${pending.size - visibleCount} more")
        }
    }
}

private fun AgentCommit.Steerable.previewText(): String = when (this) {
    is StableUserMessage -> content.previewContentText()
    is IndexEvent.Steer.TurnAborted -> message ?: abortReason.name
    is Work.Event -> notice
    is StableAgentMessage -> "$author → $recipient: ${content.previewAgentMessageText()}"
    is StableAskUserEvent -> "Answer for ask #$askId"
    is StableScheduleEvent -> "Schedule #$scheduleId: ${description.singleLine()}"
    is StableSubagentCompletedEvent -> notice
    is StableSubagentAskEvent -> notice
    is StableScriptRunExitedEvent -> {
        val id = terminalId?.value ?: "legacy session $sessionId"
        val outcome = when (status) {
            StableScriptRunExitedEvent.Status.Exited -> exitCode?.let { "exited with code $it" }
                ?: "exited (exit code unknown)"
            StableScriptRunExitedEvent.Status.Killed -> "was killed"
            StableScriptRunExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
        }
        "Script run $id ($name) $outcome: ${command.singleLine()}"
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
