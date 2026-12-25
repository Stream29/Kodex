package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessiondelete.SessionDeleteContent
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect

/** Component mounting and modal geometry only; exact open-handle wiring belongs to common content. */
public interface ApplicationPopupRenderer {
    @Composable public fun Settings(viewModel: SettingsViewModel, onClose: () -> Unit, onLogin: (GlobalSettingsEffect.OpenLogin) -> Unit)
    @Composable public fun Rename(viewModel: SessionRenameViewModel, onClose: () -> Unit, onFailure: (Throwable) -> Unit)
    @Composable public fun Delete(viewModel: SessionDeleteViewModel, onFailure: (Throwable) -> Unit, onClose: () -> Unit)
    @Composable public fun Login(viewModel: OpenAiLoginViewModel, onClose: () -> Unit)
    @Composable public fun Directory(viewModel: WorkingDirectoryViewModel, onClose: () -> Unit)
}

/**
 * Renders the exact popup snapshot and retains one MCP consumer under Settings across Login.
 * Adds no child close policy: existing component contracts still govern their transient disposal.
 * Ordinary login-opening failures use [onOperationFailure]; cancellation is propagated.
 */
@Composable
public expect fun ApplicationPopupContent(
    viewModel: ApplicationViewModel,
    popup: ApplicationPopupState,
    renderer: ApplicationPopupRenderer,
    onOperationFailure: (Throwable) -> Unit,
    openMcpUrl: suspend (String) -> Boolean,
): Unit

/**
 * Bind [onClose] to the original popup instance. Cancel, a dismissal from [frame], and
 * each delivered `true` result each request closure once. A `false` result does not.
 * [SessionDeleteContent] handles failure reporting through [onFailure], propagates
 * cancellation and closes the child on disposal. [frame] mounts the content once
 * without taking ownership of the child.
 */
@Composable
public expect fun ApplicationSessionDeleteContent(
    viewModel: SessionDeleteViewModel,
    onFailure: (Throwable) -> Unit,
    onClose: () -> Unit,
    frame: @Composable (onDismissRequest: () -> Unit, content: @Composable () -> Unit) -> Unit,
): Unit
