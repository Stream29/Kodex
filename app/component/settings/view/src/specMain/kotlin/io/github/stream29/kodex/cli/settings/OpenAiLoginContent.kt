package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel

/**
 * Short-lived login child: unmount closes it. Launch effects are checked against the active attempt.
 * [openBrowser] returns launcher acceptance only, never authorization success; cancellation propagates.
 * [openDeviceLink] handles explicit clicks on the device-code verification link when supplied,
 * defaulting to [openBrowser] while keeping automatic authorization effects on [openBrowser].
 * Hosts supply their own launcher and modal frame, not a loopback listener or credential store.
 */
@Composable
public expect fun OpenAiLoginContent(
    viewModel: OpenAiLoginViewModel,
    onDismissRequest: () -> Unit,
    openBrowser: suspend (String) -> Boolean,
    copyText: (suspend (String) -> Boolean)? = null,
    openDeviceLink: (suspend (String) -> Boolean)? = null,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
): Unit
