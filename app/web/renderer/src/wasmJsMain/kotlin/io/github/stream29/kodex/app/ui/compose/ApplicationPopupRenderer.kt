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
import io.github.stream29.kodex.app.web.renderer.ui.BrowserGlobal
import io.github.stream29.kodex.app.web.renderer.ui.JsFunctionClass
import io.github.stream29.kodex.app.web.renderer.ui.WithSettingsEditorHost
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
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
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.js.JsAny

internal val LocalSettingsVisualScope = staticCompositionLocalOf { false }

@Composable
internal fun rememberComposeApplicationPopupRenderer(
    openExternalUrl: suspend (String) -> Boolean,
): ApplicationPopupRenderer {
    val open = rememberUpdatedState(openExternalUrl)
    val directory = rememberComposeDirectoryPickerRenderer()
    val settings = rememberComposeSettingsRootRenderer(directory)
    return remember(open, settings, directory) { ComposeApplicationPopups(open, settings, directory) }
}

private class ComposeApplicationPopups(
    private val open: State<suspend (String) -> Boolean>,
    private val settings: SettingsRootRenderer,
    private val directory: DirectoryPickerRenderer,
) : ApplicationPopupRenderer {
    @Composable
    override fun Settings(viewModel: SettingsViewModel, onClose: () -> Unit, onLogin: (GlobalSettingsEffect.OpenLogin) -> Unit) {
        WithSettingsEditorHost {
            CompositionLocalProvider(LocalSettingsVisualScope provides true) {
                SettingsContent(
                    viewModel, settings, onClose, onLogin,
                    LocalGraphicalHostCapabilities.current.copy(frontendErrorHooks = false, sidebarWidths = false),
                )
            }
        }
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
        CompositionLocalProvider(LocalSettingsVisualScope provides true) {
            if (!LocalGraphicalHostCapabilities.current.providerLogin) {
                ApplicationDialog("Provider sign-in unavailable", onClose) {
                    UiText("Sign in using the Native client.")
                    UiAction("Close", onClose)
                }
            } else {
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

internal fun copyWebClipboard(value: String, done: (Boolean) -> Unit, onUnavailable: () -> Boolean) {
    try {
        val clipboard = BrowserGlobal.navigator?.clipboard
        if (clipboard != null && clipboard.writeTextRef is JsFunctionClass) {
            clipboard.writeText(value).then<JsAny?>(
                onFulfilled = {
                    done(true)
                    null
                },
                onRejected = {
                    done(false)
                    null
                },
            )
        } else {
            done(onUnavailable())
        }
    } catch (_: Throwable) {
        done(false)
    }
}

@Composable
internal fun BrowserSignOutConfirmation(signOut: BrowserSignOutAction) {
    val workspaceScope = rememberCoroutineScope()
    val message = signOut.confirmationMessage ?: return
    val dismiss: () -> Unit = { if (!signOut.pending) signOut.dismissConfirmation?.invoke() }
    ApplicationDialog("Sign out with unsent drafts?", dismiss) {
        val dialog = LocalSceneFocusScope.current
        if (dialog != null) DisposableEffect(dialog) {
            onDispose {
                // The underlying Settings entry may already be gone. Allow only this layer's exit,
                // not intervening input, a new focus owner or a replacement dialog.
                if (dialog.isTop) {
                    val afterExit = dialog.generation + 1
                    workspaceScope.launch {
                        withFrameNanos { }
                        if (dialog.generation == afterExit && !dialog.isTop) {
                            dialog.host.top?.focusSafeAnchor(allowOccupied = true)
                        }
                    }
                }
            }
        }
        UiText(message)
        UiActions {
            UiAction("Cancel", onClick = dismiss, enabled = !signOut.pending, autoFocus = true)
            UiAction(
                label = "Sign out",
                onClick = { signOut.confirm?.invoke() },
                enabled = !signOut.pending && signOut.confirm != null,
                role = UiActionRole.Destructive,
            )
        }
    }
}

@Composable
internal fun ApplicationDialog(title: String, onClose: () -> Unit, showTitle: Boolean = true, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onClose) {
        val settings = LocalSettingsVisualScope.current
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(if (settings) 28.dp else 8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = if (settings) 6.dp else 0.dp,
        ) {
            Column(
                Modifier.widthIn(max = 760.dp).heightIn(max = 720.dp).verticalScroll(rememberScrollState())
                    .padding(if (settings) 24.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showTitle) UiText(title, UiTextRole.Title)
                content()
            }
        }
    }
}
