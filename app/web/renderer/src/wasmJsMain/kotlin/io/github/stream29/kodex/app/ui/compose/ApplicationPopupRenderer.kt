@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.ui.compose.EditorDialog as Dialog
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.ui.formatCopiedIdToast
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.cli.app.ApplicationPopupRenderer
import io.github.stream29.kodex.cli.app.ApplicationSessionDeleteContent
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.cli.settings.OpenAiLoginContent
import io.github.stream29.kodex.cli.settings.SettingsContent
import io.github.stream29.kodex.cli.settings.SettingsRootRenderer
import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.WorkingDirectoryContent
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Composable
internal fun rememberComposeApplicationPopupRenderer(
    browserSession: BrowserSessionDisplay? = null,
    openExternalUrl: suspend (String) -> Boolean,
): ApplicationPopupRenderer {
    val open = rememberUpdatedState(openExternalUrl)
    val settings = rememberComposeSettingsRootRenderer(browserSession)
    val directory = rememberComposeDirectoryPickerRenderer()
    return remember(open, settings, directory) { ComposeApplicationPopups(open, settings, directory) }
}

private class ComposeApplicationPopups(
    private val open: State<suspend (String) -> Boolean>,
    private val settings: SettingsRootRenderer,
    private val directory: DirectoryPickerRenderer,
) : ApplicationPopupRenderer {
    @Composable
    override fun Settings(viewModel: SettingsViewModel, onClose: () -> Unit, onLogin: (OpenAiOAuthTarget) -> Unit) {
        SettingsContent(
            viewModel, settings, onClose, onLogin,
            LocalGraphicalHostCapabilities.current.copy(frontendErrorHooks = false, sidebarWidths = false),
        )
    }
    @Composable
    override fun Rename(viewModel: SessionRenameViewModel, onClose: () -> Unit, onFailure: (Throwable) -> Unit) {
        ComposeSessionRenamePopup(viewModel, onClose, onFailure = onFailure)
    }
    @Composable
    override fun Delete(viewModel: SessionDeleteViewModel, onFailure: (Throwable) -> Unit, onClose: () -> Unit) {
        ApplicationSessionDeleteContent(viewModel, onFailure, onClose) { dismiss, content ->
            ApplicationDialog("Delete Session", dismiss, showTitle = false, content = content)
        }
    }
    @Composable
    override fun Login(viewModel: OpenAiLoginViewModel, onClose: () -> Unit) {
        if (!LocalGraphicalHostCapabilities.current.providerLogin) {
            ApplicationDialog("Provider sign-in unavailable", onClose) {
                UiText("Sign in using the Native client.")
                io.github.stream29.kodex.frontend.component.widgets.ui.UiAction("Close", onClose)
            }
            return
        }
        OpenAiLoginContent(
            viewModel = viewModel,
            onDismissRequest = onClose,
            openBrowser = { open.value(it) },
            copyText = ::copyBrowserText,
            openDeviceLink = ::openBrowserExternalUrl,
        ) { title, dismiss, content ->
            ApplicationDialog(title, dismiss, content = content)
        }
    }
    @Composable
    override fun Directory(viewModel: WorkingDirectoryViewModel, onClose: () -> Unit) {
        WorkingDirectoryContent(viewModel, directory, onClose, onSelected = onClose)
    }
}

public actual suspend fun openBrowserExternalUrl(url: String): Boolean = when (val result = openExternalUrl(url)) {
    OpenExternalUrlResult.Started -> true
    is OpenExternalUrlResult.Failed -> error(result.message)
}

internal suspend fun copyBrowserText(value: String): Boolean =
    suspendCancellableCoroutine { continuation ->
        copyWebClipboard(value, { ok -> if (continuation.isActive) continuation.resume(ok) }) { false }
    }

@Composable
internal fun rememberBrowserIdCopy(
    toastHost: FrontendToastHost?,
): (String) -> Unit {
    val scope = rememberCoroutineScope()
    return remember<(String) -> Unit>(scope, toastHost) {
        { text ->
            // Start the Clipboard API call in the input dispatch to preserve browser user activation.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (copyBrowserText(text)) toastHost?.show(formatCopiedIdToast(text), FrontendToastSeverity.Info)
                else toastHost?.show("Could not copy ID", FrontendToastSeverity.Error)
            }
        }
    }
}

@JsFun(
    """(value, done, onUnavailable) => {
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                navigator.clipboard.writeText(value).then(() => done(true), () => done(false));
            } else { done(onUnavailable()); }
        } catch (_) { done(false); }
    }""",
)
internal external fun copyWebClipboard(value: String, done: (Boolean) -> Unit, onUnavailable: () -> Boolean)

@Composable
internal fun ApplicationDialog(title: String, onClose: () -> Unit, showTitle: Boolean = true, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onClose) {
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                Modifier.widthIn(max = 760.dp).heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showTitle) UiText(title, UiTextRole.Title)
                content()
            }
        }
    }
}
