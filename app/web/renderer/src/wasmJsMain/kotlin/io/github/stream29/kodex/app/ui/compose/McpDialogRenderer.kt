package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.compose.EditorDialog as Dialog
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable internal fun rememberComposeMcpDialogRenderer(): McpDialogRenderer = remember { ComposeMcpDialogs() }

private class ComposeMcpDialogs : McpDialogRenderer {
    @Composable override fun Editor(
        editor: McpSettingsDialog.Editing, environments: List<EnvironmentDescriptor>,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit, onSave: () -> Unit,
    ) {
        McpEditorContent(editor, rememberComposeSettingsRenderer(), environments, onDraftChange, onDismiss, onSave) { title, dismiss, content ->
            McpDialogFrame(title, dismiss, content)
        }
    }
    @Composable override fun Details(
        server: McpServerSettingsState, environments: List<EnvironmentDescriptor>, operationError: String?, settingEnabled: Boolean,
        onDismiss: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
        onSetEnabled: () -> Unit, onLogin: () -> Unit, onCancelLogin: () -> Unit, onLogout: () -> Unit, onReconnect: () -> Unit,
        manualAuthorization: McpManualAuthorization?,
    ) {
        val manual = manualAuthorization?.takeIf { it.isActive() }
        McpDetailsContent(server, environments, operationError, settingEnabled,
            onDismiss, onEdit, onDelete, onSetEnabled, onLogin, manual?.cancel ?: onCancelLogin, onLogout, onReconnect,
            loginAvailable = LocalGraphicalHostCapabilities.current.providerLogin,
            manualAuthorization = null,
        ) { title, dismiss, content ->
            McpDialogFrame(title, dismiss) {
                if (manual != null) McpBrowserAuthorization(manual, showCancel = server.authentication != McpAuthenticationState.Authorizing)
                content()
            }
        }
    }
    @Composable override fun Deleting(
        server: McpServerSettingsState, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    ) {
        McpDeleteContent(server, error, deleting, onDismiss, onConfirm) { title, dismiss, content -> McpDialogFrame(title, dismiss, content) }
    }
}

@Composable private fun McpBrowserAuthorization(authorization: McpManualAuthorization, showCancel: Boolean) = key(authorization) {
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

@Composable private fun McpDialogFrame(
    title: String, onDismiss: () -> Unit, body: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(8.dp), color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Box(Modifier.widthIn(max = 760.dp).heightIn(max = 640.dp).padding(12.dp)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    UiText(title, UiTextRole.Title, maximumLines = 2)
                    Column(
                        Modifier.weight(1f, fill = false).semantics { contentDescription = "MCP dialog content" }
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { body() }
                }
            }
        }
    }
}
