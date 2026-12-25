package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey

/** OSC 52 payload for writing text to the terminal's clipboard. */
public expect fun terminalClipboardControlSequence(value: String): String

/**
 * Renders the Application-owned singleton [viewModel].
 *
 * [statusBarRows] and [statusBar] are visual layout inputs for the host's shared runtime controls.
 * [onOpenSettings] keeps settings reachable when daemon onboarding replaces those controls.
 * [onSubmit] carries the input-confirmed revision to the Application owner. Unmounting this
 * screen does not close the Composer or cancel work already accepted by that owner.
 */
@Composable
public expect fun NewSessionScreen(
    viewModel: NewSessionViewModel,
    columns: Int,
    rows: Int,
    newLineKey: NewLineKey,
    statusBarRows: (Int) -> Int,
    onSubmit: (expectedRevision: Long) -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    statusBar: @Composable (Int) -> Unit,
): Unit
