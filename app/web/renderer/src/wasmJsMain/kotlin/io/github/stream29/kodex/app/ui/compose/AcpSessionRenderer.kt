package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.runtimeconfiguration.RuntimeMenuEntry
import io.github.stream29.kodex.cli.settings.NewLineKey

internal class ComposeAcpSessionState(val history: LazyListState = LazyListState()) {
    val rawAssistantRows = mutableStateMapOf<Int, Boolean>()
    /**
     * Last settled content height per commit row. Assistant Markdown fills in after composition, so a
     * row recomposed on tab return is briefly empty; without a height floor the lazy list would
     * normalize the retained scroll offset against those empty rows and jump to the latest edge.
     */
    val rowHeights = HashMap<Int, Int>()
    val index = LazyListState()
    var indexFollowsLatest by mutableStateOf(true)
}

@Composable
internal fun ComposeAcpSession(
    viewModel: AcpSessionTabViewModel,
    widgetState: ComposeAcpSessionState,
    newLineKey: NewLineKey,
    onOpenSettings: () -> Unit,
) = key(viewModel) {
    val state by viewModel.state.collectAsState()
    val ask by viewModel.askUser.state.collectAsState()
    val pendingInputs by viewModel.composer.pendingInputs.collectAsState()
    val followsLatest by viewModel.history.followsLatest.collectAsState()
    val duration by viewModel.history.activeTurnDuration.collectAsState()
    val running = state.session?.state as? AcpSessionStateValue.Running
    val pendingAsk = ask as? AcpAskUserState.Pending
    ComposeSessionPageLayout("ACP session page") {
        val questionHeight = minOf(280.dp, maxHeight * .65f)
        val editorLines = if (maxHeight < 300.dp) 2 else 6
        Box(Modifier.fillMaxWidth().layoutId(SessionHistoryRegion)) {
            ComposeAcpHistory(viewModel.history, widgetState, running)
        }
        if (pendingAsk != null) {
            AcpAskUserForm(viewModel.askUser, pendingAsk, Modifier.heightIn(max = questionHeight), online = state.session?.online == true)
        }
        if (pendingInputs.isNotEmpty()) AcpQueuedInputs(pendingInputs)
        ComposeHistorySeparator(
            label = duration?.let { "Worked for ${it.formatWebDuration()}" },
            showScrollToLatest = !followsLatest,
            actionDescription = "Jump to latest",
            onScrollToLatest = viewModel.history::requestScrollToLatest,
        )
        AcpComposer(viewModel.composer, newLineKey, editorLines)
        AcpStatusBar(state, viewModel, pendingAsk != null, onOpenSettings)
    }
}

@Composable
private fun AcpQueuedInputs(inputs: List<QueuedAcpPrompt>) {
    Column(Modifier.fillMaxWidth().semantics { contentDescription = "Queued prompts" }) {
        Text("Queued (${inputs.size})", style = MaterialTheme.typography.labelMedium)
        inputs.take(6).forEach { input ->
            key(input.messageId) {
                Text(acpQueuedPromptPreview(input), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (inputs.size > 6) Text("+${inputs.size - 6} more", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AcpComposer(model: AcpComposerViewModel, newLineKey: NewLineKey, editorLines: Int) {
    val state by model.state.collectAsState()
    val submitting = state.submission == AcpComposerSubmission.Submitting
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ComposeComposerCard(
            variant = ComposerCardVariant.Docked,
            editor = {
                Box(Modifier.fillMaxWidth().semantics { contentDescription = "ACP message" }) {
                    UiEditor(
                        text = state.text, cursorOffset = state.cursorOffset, revision = state.revision,
                        readOnly = submitting, maximumLines = editorLines, submitKey = newLineKey.submitKey,
                        onChange = { text, offset ->
                            model.update(text, offset)
                            model.state.value.revision
                        },
                        onSubmit = { text, _ ->
                            val current = model.state.value
                            if (current.canSubmit && current.text == text) model.submit(current.revision)
                        },
                    )
                }
            },
        )
        if (state.awaitingAnswer) {
            UiText("New prompts will queue until you answer the questionnaire.", UiTextRole.Supporting)
        }
        if (submitting) UiText("Queuing…", UiTextRole.Supporting)
        (state.submission as? AcpComposerSubmission.Failed)?.let { UiText(it.message, UiTextRole.Error) }
    }
}

@Composable
private fun AcpStatusBar(
    state: AcpSessionTabState,
    model: AcpSessionTabViewModel,
    hasPendingAsk: Boolean,
    onOpenSettings: () -> Unit,
) {
    val status = rememberComposeAgentStatusRenderer()
    val session = state.session
    val canConfigure = session?.online == true && session.state != AcpSessionStateValue.Attaching && !state.configuring
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        (state.actionError ?: state.streamError)?.let { UiText(it, UiTextRole.Error, maximumLines = 2) }
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                if (session?.state == AcpSessionStateValue.Stopped) AcpStatusBadge("Stopped", awaitingRecovery = false)
                if (state.awaitingRecovery) AcpStatusBadge("Awaiting recovery", awaitingRecovery = true)
                status.Text(when {
                    session == null -> "Loading session…"
                    !session.online && hasPendingAsk -> "Environment offline. You can still answer."
                    !session.online -> "Environment offline"
                    state.streamStatus == AcpStreamStatus.AuthenticationExpired -> "Authentication expired"
                    state.streamStatus == AcpStreamStatus.Reconnecting -> "Reconnecting…"
                    state.streamStatus == AcpStreamStatus.Connecting || session.state == AcpSessionStateValue.Attaching -> "Connecting…"
                    else -> "Online"
                })
                session?.usage?.let { status.Metrics(AgentStatusMetrics(it.used, it.size, null)) }
                CompositionLocalProvider(LocalFlatStatusControls provides true) {
                    for (option in session?.configOptions.orEmpty()) {
                        key(option.id) {
                            val label = option.options.firstOrNull { it.value == option.currentValue }?.name
                                ?: option.currentValue.ifBlank { option.name }
                            RuntimeMenuButton(
                                option.name, label,
                                option.options.map { choice ->
                                    RuntimeMenuEntry.Command(choice.value, choice.name, choice.value == option.currentValue) {
                                        model.setSessionConfig(option.id, choice.value)
                                    }
                                },
                                canConfigure, Modifier.widthIn(max = 180.dp),
                            )
                        }
                    }
                }
                if (session != null) {
                    ToolWindowTooltip("Working directory: ${session.cwd}") {
                        Text(
                            session.cwd, Modifier.widthIn(max = 220.dp).semantics { contentDescription = "Working directory: ${session.cwd}" },
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (state.canStop) status.Action("Stop", !state.stopping, model::stopSession)
            status.Settings(onOpenSettings)
        }
    }
}

@Composable
private fun AcpStatusBadge(label: String, awaitingRecovery: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = if (awaitingRecovery) colors.tertiaryContainer else colors.surfaceContainerHigh,
        contentColor = if (awaitingRecovery) colors.onTertiaryContainer else colors.onSurfaceVariant,
    ) {
        Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
    }
}
