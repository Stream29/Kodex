package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.ui.Alignment
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.drawBehind
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.padding
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Text
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.cli.components.TuiTheme
import io.github.stream29.kodex.cli.components.ScrollState
import io.github.stream29.kodex.cli.components.TuiButton
import io.github.stream29.kodex.cli.components.verticalScroll
import io.github.stream29.kodex.cli.components.wrapToTerminalWidth
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
import kotlin.io.encoding.Base64

@Composable
public actual fun NewSessionScreen(
    viewModel: NewSessionViewModel,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    statusBarRows: (Int) -> Int,
    onSubmit: (expectedRevision: Long) -> Unit,
    onOpenSettings: (() -> Unit)?,
    statusBar: @Composable (Int) -> Unit,
) {
    if (columns <= 0 || rows <= 0) return
    val groupWidth = minOf(columns, 80)
    val environments by viewModel.environments.collectAsState()
    if (environments.none { it.status == EnvironmentStatus.Online }) {
        val scroll = remember { ScrollState() }
        Box(modifier = Modifier.width(columns).height(rows).clipToBounds(), contentAlignment = Alignment.Center) {
            Column(Modifier.width(groupWidth).verticalScroll(scroll)) {
                NewSessionDaemonOnboarding(viewModel.daemonRegistrationCommand, groupWidth, onOpenSettings)
            }
        }
        return
    }
    val workspace = viewModel.workspace?.collectAsState()?.value
    val selectedId = workspace?.environmentId ?: viewModel.environmentId.collectAsState().value
    val target = workspace?.selectedTarget ?: WorkspaceTarget.BuiltIn(selectedId)
    val targets by viewModel.workspaceTargets.collectAsState()
    val selectedOnline = targets.firstOrNull { it.target == target }?.online ?: (target is WorkspaceTarget.BuiltIn &&
        environments.any { it.status == EnvironmentStatus.Online && it.environmentId.value == selectedId })
    if (!selectedOnline) {
        val scroll = remember { ScrollState() }
        Box(modifier = Modifier.width(columns).height(rows).clipToBounds(), contentAlignment = Alignment.Center) {
            Column(Modifier.width(groupWidth).verticalScroll(scroll)) {
                Text("Select an online workspace to continue.", textStyle = TuiTheme.typography.supporting)
                statusBar(groupWidth)
            }
        }
        return
    }
    val statusRows = statusBarRows(groupWidth).coerceAtLeast(0)
    val title = "Start a new session"
    val description = "Describe a task to work on together."
    // Leave an extra row for word wrapping at narrow widths.
    fun textRows(text: String): Int = (text.length + groupWidth - 1) / groupWidth +
        if (text.length > groupWidth) 1 else 0
    val titleRows = textRows(title)
    val descriptionRows = textRows(description)
    val bordered = groupWidth >= 5 && rows >= statusRows + 3
    val borderRows = if (bordered) 2 else 0
    val showTitle = rows >= statusRows + 1 + borderRows + titleRows
    val showDescription = showTitle && rows >= statusRows + 1 + borderRows + titleRows + descriptionRows
    val editorRows = (rows - statusRows - (if (showTitle) titleRows else 0) -
        (if (showDescription) descriptionRows else 0) - borderRows).coerceAtLeast(1)
    val scroll = remember { ScrollState() }
    val borderColor = TuiTheme.colorScheme.onSurfaceVariant
    Box(modifier = Modifier.width(columns).height(rows).clipToBounds(), contentAlignment = Alignment.Center) {
        Column(modifier = Modifier.width(groupWidth).verticalScroll(scroll)) {
            if (showTitle) Text(title, textStyle = TuiTheme.typography.title)
            if (showDescription) Text(description, textStyle = TuiTheme.typography.supporting)
            val submit: (Long) -> Unit = { revision ->
                if ((viewModel.workspace?.value?.selectedTarget ?: WorkspaceTarget.BuiltIn(viewModel.environmentId.value)) == target &&
                    selectedOnline) onSubmit(revision)
            }
            NewSessionDraft(viewModel.composer, newLineKey, submit, maximumEditorLines = editorRows) { content ->
                Box(Modifier.width(groupWidth).newSessionComposerBorder(bordered, borderColor)) { content() }
            }
            statusBar(groupWidth)
        }
    }
}

internal fun Modifier.newSessionComposerBorder(bordered: Boolean, borderColor: Color): Modifier =
    if (bordered) drawBehind {
        drawText(0, 0, "┌" + "─".repeat((width - 2).coerceAtLeast(0)) + "┐", foreground = borderColor)
        for (row in 1 until height - 1) {
            drawText(row, 0, "│", foreground = borderColor)
            drawText(row, width - 1, "│", foreground = borderColor)
        }
        drawText(height - 1, 0, "└" + "─".repeat((width - 2).coerceAtLeast(0)) + "┘", foreground = borderColor)
    }.padding(1) else this

@Composable
internal fun NewSessionDaemonOnboarding(
    registrationCommand: String,
    columns: Int,
    onOpenSettings: (() -> Unit)?,
    copyCommand: (String) -> Unit = ::writeTerminalClipboard,
) {
    Text("No execution daemons are online", textStyle = TuiTheme.typography.title)
    Text("Use the environment ID and daemon token from your administrator. Register on the execution machine:", textStyle = TuiTheme.typography.supporting)
    registrationCommand.wrapToTerminalWidth(columns).forEach { Text(it) }
    TuiButton(label = if (columns >= 27) "Copy registration command" else "Copy") { copyCommand(registrationCommand) }
    Text(
        "Then run `kodex daemon run` on that machine and keep it running. The session editor will appear once a daemon is online.",
        textStyle = TuiTheme.typography.supporting,
    )
    if (onOpenSettings != null) TuiButton(label = "Settings", onClick = onOpenSettings)
}

internal fun terminalClipboardControlSequence(value: String): String =
    "\u001B]52;c;${Base64.encode(value.encodeToByteArray())}\u0007"

private fun writeTerminalClipboard(value: String) {
    print(terminalClipboardControlSequence(value))
}
