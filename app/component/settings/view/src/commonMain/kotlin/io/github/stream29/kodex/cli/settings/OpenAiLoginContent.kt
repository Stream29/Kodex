package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginEffect
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginState
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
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
    val scope = rememberCoroutineScope()
    val deviceAttemptId = (state as? OpenAiLoginState.WaitingForDeviceCode)?.attemptId
    var actionFeedback by remember(viewModel, deviceAttemptId) { mutableStateOf<String?>(null) }
    val dismiss = { viewModel.cancel(); onDismissRequest() }
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is OpenAiLoginEffect.OpenExternalUrl -> if (viewModel.isActive(effect.attemptId)) {
                    val opened = try {
                        currentOpenBrowser(effect.url)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (opened) {
                        viewModel.onBrowserOpened(effect.attemptId)
                    } else {
                        viewModel.onBrowserOpenFailed(effect.attemptId)
                    }
                }
            }
        }
    }
    frame("Sign in to OpenAI", dismiss) {
        UiColumn {
            when (val current = state) {
                OpenAiLoginState.Ready -> {
                    UiText("Sign in with your ChatGPT subscription using device code verification.")
                    UiActions {
                        UiAction("Cancel", onClick = dismiss)
                        UiAction("Start sign-in", onClick = viewModel::start, role = UiActionRole.Primary)
                    }
                }
                OpenAiLoginState.Preparing -> {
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
                                actionFeedback = "Could not open verification link. Use Copy link below."
                                return@UiAction
                            }
                            val opener = currentOpenDeviceLink ?: currentOpenBrowser
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                if (!viewModel.isActive(attemptId)) return@launch
                                val opened = try {
                                    opener(verificationUrl)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    false
                                }
                                if (viewModel.isActive(attemptId)) {
                                    actionFeedback = if (opened) null else "Could not open verification link. Use Copy link below."
                                }
                            }
                        })
                        if (currentCopyText != null) {
                            UiAction("Copy link", onClick = {
                                val copier = currentCopyText ?: return@UiAction
                                scope.launch {
                                    val ok = runCatching { copier(current.verificationUrl) }.getOrDefault(false)
                                    actionFeedback = if (ok) "Link copied." else "Clipboard unavailable."
                                }
                            })
                        }
                    }
                    UiText("2. Enter this one-time user code (expires in 15 minutes):")
                    UiProse(current.userCode)
                    if (currentCopyText != null) {
                        UiActions {
                            UiAction("Copy code", role = UiActionRole.Primary, onClick = {
                                val copier = currentCopyText ?: return@UiAction
                                scope.launch {
                                    val ok = runCatching { copier(current.userCode) }.getOrDefault(false)
                                    actionFeedback = if (ok) "Code copied." else "Clipboard unavailable."
                                }
                            })
                        }
                    }
                    actionFeedback?.let { feedback ->
                        UiText(feedback, UiTextRole.Supporting)
                    }
                    UiText("Waiting for authorization…", UiTextRole.Supporting)
                    UiActions { UiAction("Cancel", onClick = dismiss) }
                }
                is OpenAiLoginState.BrowserOpenFailed -> {
                    UiText("Kodex could not open a browser.")
                    viewModel.manualAuthorizationUrl(current.attemptId)?.let {
                        UiText("Open this address in your browser:", UiTextRole.Supporting)
                        UiProse(it, UiTextRole.Supporting)
                    }
                    UiActions {
                        UiAction("Cancel", onClick = dismiss)
                        UiAction("Retry browser", onClick = { viewModel.retryBrowser(current.attemptId) }, role = UiActionRole.Primary)
                    }
                }
                OpenAiLoginState.Completed -> {
                    UiText("Sign-in complete")
                    UiActions { UiAction("Close", onClick = dismiss, role = UiActionRole.Primary) }
                }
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
