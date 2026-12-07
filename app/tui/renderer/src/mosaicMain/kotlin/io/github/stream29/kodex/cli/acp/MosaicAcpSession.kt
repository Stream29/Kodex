package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.layout.*
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Arrangement
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.app.acp.view.AcpSessionContent
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.cli.app.AgentStatusMetrics
import io.github.stream29.kodex.cli.app.MosaicHistorySeparatorRenderer
import io.github.stream29.kodex.cli.app.liveTurnDurationLabel
import io.github.stream29.kodex.cli.app.terminalStatusMetricsLabel
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.settings.NewLineKey

@Composable
public actual fun MosaicAcpSession(
    viewModel: AcpSessionTabViewModel,
    history: LazyListState,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    onOpenSettings: () -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    AcpSessionContent(viewModel) { state, model, submit ->
        val composer by model.composer.state.collectAsState()
        val queued by model.composer.pendingInputs.collectAsState()
        val ask = model.askUser.state.collectAsState().value as? AcpAskUserState.Pending
        val window by model.history.window.collectAsState()
        val followsLatest by model.history.followsLatest.collectAsState()
        val duration by model.history.activeTurnDuration.collectAsState()
        val session = state.session
        val running = session?.state as? AcpSessionStateValue.Running
        val runningLabel = when (running?.phase) {
            null -> null
            AcpRunningPhase.Cancelling -> "Cancelling…"
            else -> "Running…"
        }
        val online = session?.online == true
        val error = (composer.submission as? AcpComposerSubmission.Failed)?.message ?: state.actionError ?: state.streamError
        val notice = error ?: when {
            session == null -> "Loading session…"
            !online && ask != null -> "You can still answer while the environment is offline"
            !online -> "Environment offline (read only)"
            composer.handoffPending -> composer.handoffNotice
            ask != null || composer.awaitingAnswer -> "New prompts are queued while awaiting an answer"
            else -> composer.handoffNotice
        }
        val choices = session?.configOptions.orEmpty().filter { it.type == "select" && it.options.isNotEmpty() }.map { option ->
            key(option.id) { option to rememberTuiDropdownState() }
        }
        val canConfigure = online && session.state != AcpSessionStateValue.Attaching && !state.configuring
        val desiredComposerRows = remember(composer.text, columns) {
            TextInputLayout.create(
                TextInputValue(composer.text, composer.text.length), columns,
                firstLinePrefix = "> ", continuationLinePrefix = "  ", softWrap = true,
            ).rowCount
        }
        val layout = measureMosaicAcpPage(rows, ask != null, queued.size, desiredComposerRows, notice != null)
        val outerScroll = rememberScrollState()
        TuiPopupHost(Modifier.width(columns).height(rows)) {
            val frame = if (layout.scrollOuter) Modifier.verticalScroll(outerScroll) else Modifier
            Column(frame.fillMaxWidth()) {
                MosaicAcpHistory(model.history, history, layout.historyRows, runningLabel)
                if (ask != null) MosaicAcpAskForm(model.askUser, ask, columns, layout.askRows, online)
                AcpQueuePreview(queued, layout.queueRows)
                MosaicHistorySeparatorRenderer(columns, latestLabel = "Jump to latest").Separator(
                    label = duration?.let(::liveTurnDurationLabel),
                    showScrollToLatest = !followsLatest || window.hasNewer,
                    onScrollToLatest = model.history::requestScrollToLatest,
                )
                if (layout.showNotice && notice != null) {
                    EllipsizedText(
                        notice.lineSequence().first(),
                        color = if (error != null) TuiTheme.colorScheme.error else TuiTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(Modifier.fillMaxWidth().height(layout.composerRows)) {
                    UiEditor(
                        text = composer.text,
                        cursorOffset = composer.cursorOffset,
                        revision = composer.revision,
                        readOnly = !online || composer.submission == AcpComposerSubmission.Submitting,
                        autoFocus = ask == null && !composer.awaitingAnswer,
                        maximumLines = layout.composerRows,
                        submitKey = newLineKey.submitKey,
                        onChange = { text, offset ->
                            model.composer.update(text, offset)
                            model.composer.state.value.revision
                        },
                        onSubmit = { text, offset ->
                            val current = model.composer.state.value
                            if (current.canSubmit && current.text == text && current.cursorOffset == offset) {
                                model.composer.submit(current.revision)
                            }
                        },
                    )
                }
                AcpStatusBar(
                    columns, state, composer, choices, canConfigure, queued.size,
                    onSubmit = submit, onStop = model::stopSession, onOpenSettings = onOpenSettings,
                )
            }
            AcpStatusMenus(choices, canConfigure, model::setSessionConfig)
        }
    }
}

@Composable
private fun AcpQueuePreview(queued: List<QueuedAcpPrompt>, rows: Int) {
    if (rows < 2 || queued.isEmpty()) return
    val list = rememberLazyListState()
    Column(Modifier.fillMaxWidth().height(rows)) {
        EllipsizedText("Queued (${queued.size})", textStyle = TuiTheme.typography.title)
        LazyColumn(Modifier.fillMaxWidth().height(rows - 1), state = list) {
            items(queued, key = { it.messageId }) { prompt ->
                val preview = remember(prompt) { acpQueuedPromptPreview(prompt).lineSequence().joinToString(" ") }
                EllipsizedText("  $preview", textStyle = TuiTheme.typography.supporting)
            }
        }
    }
}

@Composable
private fun AcpStatusBar(
    columns: Int,
    state: AcpSessionTabState,
    composer: AcpComposerState,
    choices: List<Pair<AcpConfigOption, TuiDropdownState>>,
    canConfigure: Boolean,
    queuedCount: Int,
    onSubmit: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val session = state.session
    val running = session?.state as? AcpSessionStateValue.Running
    val hasQueued = queuedCount > 0 || (session?.pendingInputCount ?: 0) > 0
    val showStop = running != null || hasQueued || composer.handoffPending
    val submitLabel = if (composer.submitStopsCurrentTurn) "Submit to stop and continue" else "Submit"
    val metricsLabel = session?.usage?.let {
        terminalStatusMetricsLabel(
            AgentStatusMetrics(it.used, it.size, null),
            columns,
            if (showStop) listOf(buttonWidth(submitLabel), buttonWidth("Stop")) else listOf(buttonWidth(submitLabel)),
            buttonWidth(SettingsLabel),
        )
    }
    Row(
        Modifier.fillMaxWidth().height(1),
        horizontalArrangement = Arrangement.spacedBy(1),
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(1),
        ) {
            TuiButton(submitLabel, enabled = composer.canSubmit, onClick = onSubmit)
            if (showStop) {
                TuiButton(
                    "Stop", enabled = session?.online == true && !state.stopping &&
                        (running?.phase != AcpRunningPhase.Cancelling || hasQueued || composer.handoffPending),
                    onClick = onStop,
                )
            }
            if (!metricsLabel.isNullOrEmpty()) Text(metricsLabel)
            for ((option, dropdown) in choices) {
                key(option.id) {
                    val value = option.options.firstOrNull { it.value == option.currentValue }?.name ?: option.currentValue
                    TuiDropdownTrigger(dropdown, "${option.name}: $value".ellipsizeToTerminalWidth(24), enabled = canConfigure)
                }
            }
            if (session != null) Text(session.cwd.ellipsizeToTerminalWidth(24), textStyle = TuiTheme.typography.supporting)
        }
        TuiButton(SettingsLabel, onClick = onOpenSettings)
    }
}

@Composable
private fun BoxScope.AcpStatusMenus(
    choices: List<Pair<AcpConfigOption, TuiDropdownState>>,
    canConfigure: Boolean,
    setConfig: (String, String) -> Unit,
) {
    for ((option, dropdown) in choices) {
        key(option.id) {
            TuiDropdownMenu(dropdown, backgroundColor = TuiTheme.colorScheme.surfaceContainer) {
                option.options.forEach { choice ->
                    TuiPopupMenuItem(
                        choice.value, { setConfig(option.id, choice.value) },
                        enabled = canConfigure, selected = choice.value == option.currentValue,
                    ) { Text(choice.name) }
                }
            }
        }
    }
}
