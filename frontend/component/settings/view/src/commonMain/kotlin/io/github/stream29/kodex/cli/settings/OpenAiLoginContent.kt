package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginEffect
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginState
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.contract.settingsDiagnostic
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
public actual fun OpenAiLoginContent(
    viewModel: OpenAiLoginViewModel,
    onDismissRequest: () -> Unit,
    openBrowser: suspend (String) -> Boolean,
    copyText: (suspend (String) -> Boolean)?,
    openDeviceLink: (suspend (String) -> Boolean)?,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val currentOpenBrowser by rememberUpdatedState(openBrowser)
    val currentOpenDeviceLink by rememberUpdatedState(openDeviceLink)
    val currentCopyText by rememberUpdatedState(copyText)
    val currentDismiss by rememberUpdatedState(onDismissRequest)
    val scope = rememberCoroutineScope()
    val deviceAttemptId = (state as? OpenAiLoginState.WaitingForDeviceCode)?.attemptId
    var actionFeedback by remember(viewModel, deviceAttemptId) { mutableStateOf<String?>(null) }
    var feedbackJob by remember(viewModel, deviceAttemptId) { mutableStateOf<Job?>(null) }
    var browserDiagnostic by remember(viewModel) { mutableStateOf<String?>(null) }
    val dismiss = { viewModel.cancel(); onDismissRequest() }
    fun showFeedback(message: String?) {
        feedbackJob?.cancel()
        actionFeedback = message
        feedbackJob = if (message == null) null else scope.launch {
            delay(2_000)
            actionFeedback = null
        }
    }
    fun copyValue(attemptId: Long, value: String, success: String) {
        val copier = currentCopyText ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!viewModel.isActive(attemptId)) return@launch
            val feedback = try {
                if (copier(value)) success else "Clipboard unavailable."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.settingsDiagnostic("Copy").let { if (value.isNotEmpty()) it.replace(value, "[redacted]") else it }
            }
            if (viewModel.isActive(attemptId)) showFeedback(feedback)
        }
    }
    suspend fun openAuthorization(attemptId: Long, url: String) {
        if (!viewModel.isActive(attemptId)) return
        val diagnostic = try {
            if (currentOpenBrowser(url)) null else "Could not confirm whether the browser opened. Check your browser first before retrying."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.settingsDiagnostic("Open browser").replace(url, "[redacted]")
        }
        if (!viewModel.isActive(attemptId)) return
        browserDiagnostic = diagnostic
        if (diagnostic == null) viewModel.onBrowserOpened(attemptId) else viewModel.onBrowserOpenFailed(attemptId)
    }
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
    LaunchedEffect(viewModel) {
        if (viewModel.state.value == OpenAiLoginState.Ready) viewModel.start()
        viewModel.effects.collect { effect ->
            when (effect) {
                is OpenAiLoginEffect.OpenExternalUrl -> openAuthorization(effect.attemptId, effect.url)
            }
        }
    }
    LaunchedEffect(viewModel, state == OpenAiLoginState.Completed) {
        if (state == OpenAiLoginState.Completed) currentDismiss()
    }
    frame("Sign in to OpenAI", dismiss) {
        UiColumn {
            when (val current = state) {
                OpenAiLoginState.Ready, OpenAiLoginState.Preparing -> {
                    UiText("Preparing secure sign-in…")
                    UiActions { UiAction("Cancel", onClick = dismiss) }
                }
                is OpenAiLoginState.WaitingForAuthorization -> {
                    UiText("Waiting for browser sign-in…")
                    UiActions { UiAction("Cancel", onClick = dismiss) }
                }
                is OpenAiLoginState.WaitingForDeviceCode -> {
                    UiText("1. Open this verification link in your browser:")
                    UiProse(current.verificationUrl, UiTextRole.Supporting)
                    UiActions {
                        UiAction("Open link", onClick = {
                            val attemptId = current.attemptId
                            val verificationUrl = current.verificationUrl
                            if (!viewModel.isActive(attemptId)) return@UiAction
                            if (!isAbsoluteHttpsUrl(verificationUrl)) {
                                showFeedback("Could not open verification link. Use Copy link below.")
                                return@UiAction
                            }
                            val opener = currentOpenDeviceLink ?: currentOpenBrowser
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                if (!viewModel.isActive(attemptId)) return@launch
                                val feedback = try {
                                    if (opener(verificationUrl)) null else "Could not confirm whether the verification link opened. Check your browser first, or use Copy link below."
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    failure.settingsDiagnostic("Open verification link").replace(verificationUrl, "[redacted]")
                                }
                                if (viewModel.isActive(attemptId)) showFeedback(feedback)
                            }
                        })
                        if (currentCopyText != null) {
                            UiAction("Copy link", onClick = { copyValue(current.attemptId, current.verificationUrl, "Link copied.") })
                        }
                    }
                    UiText("2. Enter this one-time user code (expires in 15 minutes):")
                    UiProse(current.userCode)
                    if (currentCopyText != null) {
                        UiActions {
                            UiAction("Copy code", role = UiActionRole.Primary, onClick = {
                                copyValue(current.attemptId, current.userCode, "Code copied.")
                            })
                        }
                    }
                    actionFeedback?.let { feedback ->
                        UiProse(feedback, UiTextRole.Supporting)
                    }
                    UiText("Waiting for authorization…", UiTextRole.Supporting)
                    UiActions { UiAction("Cancel", onClick = dismiss) }
                }
                is OpenAiLoginState.BrowserOpenFailed -> {
                    UiText("Kodex could not confirm whether a browser opened. Check your browser before retrying.")
                    browserDiagnostic?.let { UiProse(it, UiTextRole.Error) }
                    val url = viewModel.manualAuthorizationUrl(current.attemptId)
                    if (url != null) {
                        UiText("Open this address in your browser:", UiTextRole.Supporting)
                        UiProse(url, UiTextRole.Supporting)
                    }
                    UiActions {
                        UiAction("Cancel", onClick = dismiss)
                        UiAction("Retry browser", onClick = {
                            if (url == null) viewModel.retryBrowser(current.attemptId)
                            else scope.launch(start = CoroutineStart.UNDISPATCHED) { openAuthorization(current.attemptId, url) }
                        }, role = UiActionRole.Primary)
                    }
                }
                OpenAiLoginState.Completed -> Unit
                is OpenAiLoginState.Failed -> {
                    UiText(current.message, UiTextRole.Error)
                    UiActions {
                        UiAction("Cancel", onClick = dismiss)
                        UiAction("Try again", onClick = viewModel::start, role = UiActionRole.Primary)
                    }
                }
            }
        }
    }
}

private fun isAbsoluteHttpsUrl(url: String): Boolean {
    if (url.isEmpty() || url != url.trim()) return false
    if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
    if (!url.startsWith("https://", ignoreCase = true)) return false
    val rest = url.substring("https://".length)
    val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, end)
    if (authority.isEmpty() || '@' in authority) return false
    return if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        close > 1 && (close == authority.lastIndex || parsePort(authority.substring(close + 1)))
    } else {
        val colon = authority.indexOf(':')
        if (colon < 0) authority != "." && authority != ".."
        else colon > 0 && authority.substring(0, colon).let { it != "." && it != ".." } && parsePort(authority.substring(colon))
    }
}

private fun parsePort(suffix: String): Boolean {
    if (!suffix.startsWith(':') || suffix.length <= 1) return false
    val port = suffix.substring(1).toIntOrNull() ?: return false
    return port in 1..65535
}
