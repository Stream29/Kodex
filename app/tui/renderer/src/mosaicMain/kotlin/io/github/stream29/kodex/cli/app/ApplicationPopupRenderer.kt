package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.TuiDialog
import io.github.stream29.kodex.app.tui.components.tuiColorSchemeFor
import io.github.stream29.kodex.app.tui.renderer.sessionrename.SessionRenamePopup
import io.github.stream29.kodex.cli.settings.OpenAiLoginPopup
import io.github.stream29.kodex.cli.settings.SettingsPopup
import io.github.stream29.kodex.app.tui.renderer.workingdirectory.WorkingDirectoryPopup
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect

@Composable
public actual fun BoxScope.rememberMosaicApplicationPopupRenderer(): ApplicationPopupRenderer =
    remember(this) { MosaicApplicationPopups(this) }

private class MosaicApplicationPopups(private val scope: BoxScope) : ApplicationPopupRenderer {
    @Composable
    override fun Settings(viewModel: SettingsViewModel, onClose: () -> Unit, onLogin: (GlobalSettingsEffect.OpenLogin) -> Unit) {
        with(scope) {
            TuiTheme(colorScheme = tuiColorSchemeFor(LocalTerminalState.current.theme)) {
                SettingsPopup(viewModel, onClose, onLogin)
            }
        }
    }
    @Composable
    override fun Rename(viewModel: SessionRenameViewModel, onClose: () -> Unit, onFailure: (Throwable) -> Unit) {
        with(scope) { SessionRenamePopup(viewModel, onClose, onClose, onFailure = {}) }
    }
    @Composable
    override fun Delete(viewModel: SessionDeleteViewModel, onFailure: (Throwable) -> Unit, onClose: () -> Unit) {
        ApplicationSessionDeleteContent(viewModel, onFailure, onClose) { dismiss, content ->
            with(scope) {
                TuiDialog(
                    onDismissRequest = dismiss,
                    modifier = Modifier.width(52).background(TuiTheme.colorScheme.surfaceContainer),
                    content = content,
                )
            }
        }
    }
    @Composable
    override fun Login(viewModel: OpenAiLoginViewModel, onClose: () -> Unit) {
        with(scope) { OpenAiLoginPopup(viewModel, onClose) }
    }
    @Composable
    override fun Directory(viewModel: WorkingDirectoryViewModel, onClose: () -> Unit) {
        with(scope) { WorkingDirectoryPopup(viewModel, onClose, onClose) }
    }
}
