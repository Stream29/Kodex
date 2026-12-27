package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun createComposeMcpDialogRenderer(
    modal: ComposeSettingsModalHost,
): McpDialogRenderer = ComposeMcpDialogs(modal)

private class ComposeMcpDialogs(
    private val modal: ComposeSettingsModalHost,
) : McpDialogRenderer {
    @Composable
    override fun Editor(
        editor: McpSettingsDialog.Editing,
        environments: List<EnvironmentDescriptor>,
        isReadOnly: () -> Boolean,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ) {
        McpEditorContent(
            editor,
            rememberComposeSettingsRenderer(),
            environments,
            isReadOnly,
            onDraftChange,
            onDismiss,
            onSave,
        ) { title, dismiss, footer, content ->
            modal(title, dismiss, "MCP dialog content", footer, content)
        }
    }

    @Composable
    override fun Deleting(
        server: McpServerSettingsState,
        error: String?,
        deleting: Boolean,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        McpDeleteContent(server, error, deleting, onDismiss, onConfirm) { title, dismiss, content ->
            modal(title, dismiss, "MCP dialog content", null, content)
        }
    }

    @Composable
    override fun ManualAuthorization(
        authorization: McpManualAuthorization,
        showCancel: Boolean,
    ) {
        McpBrowserAuthorization(authorization, showCancel)
    }

    @Composable
    override fun CopyAction(label: String, value: String) {
        val scope = rememberCoroutineScope()
        var copyJob by remember { mutableStateOf<Job?>(null) }
        var copied by remember { mutableStateOf<Boolean?>(null) }
        UiAction(
            label = when (copied) {
                true -> "Copied"
                false -> "Copy failed"
                null -> label
            },
            onClick = {
                copyJob?.cancel()
                copyJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val ok = copyBrowserText(value)
                    copied = ok
                    delay(2_000)
                    copied = null
                }
            },
        )
    }
}

@Composable
private fun McpBrowserAuthorization(authorization: McpManualAuthorization, showCancel: Boolean) = key(authorization) {
    val scope = rememberCoroutineScope()
    var diagnostic by remember { mutableStateOf(authorization.launchDiagnostic?.let { "Could not open the browser: $it" }) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var copyJob by remember { mutableStateOf<Job?>(null) }
    diagnostic?.let { UiProse(it, UiTextRole.Error) }
    UiProse(authorization.url, UiTextRole.Supporting)
    UiActions {
        UiAction("Open", onClick = {
            if (!authorization.isActive()) return@UiAction
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                diagnostic = try {
                    openBrowserExternalUrl(authorization.url)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    redactMcpDiagnostic(failure.settingsDiagnostic("Could not open the browser"), listOf(authorization.url))
                }
            }
        })
        UiAction("Copy", onClick = {
            if (!authorization.isActive()) return@UiAction
            copyJob?.cancel()
            copyJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val copied = copyBrowserText(authorization.url)
                if (!authorization.isActive()) return@launch
                feedback = if (copied) "Link copied." else "Clipboard unavailable. Copy the displayed address."
                if (copied) {
                    delay(2_000)
                    feedback = null
                }
            }
        })
        if (showCancel) UiAction("Cancel login", onClick = authorization.cancel)
    }
    feedback?.let { UiText(it, UiTextRole.Supporting) }
}
