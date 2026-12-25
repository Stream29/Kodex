package io.github.stream29.kodex.app.tui.renderer.sessionrename

import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenamePresentation

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.frontend.component.settings.view.sessionrename.SessionRenameContent
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.tui.components.TuiDialog
import io.github.stream29.kodex.app.tui.components.TuiTheme

@Composable
internal fun BoxScope.SessionRenamePopup(
    viewModel: SessionRenameViewModel,
    onDismissRequest: () -> Unit,
    onSubmitted: () -> Unit,
    presentation: SessionRenamePresentation = SessionRenamePresentation.Compact,
    onFailure: (Throwable) -> Unit = {},
) {
    val columns = LocalTerminalState.current.size.columns
    val width = if (presentation == SessionRenamePresentation.Labeled) {
        (columns - 4).coerceIn(1, 72)
    } else {
        (columns - 4).coerceIn(1, 48)
    }
    SessionRenameContent(viewModel, onSubmitted, presentation, onFailure, onDismissRequest = onDismissRequest, frame = { content ->
        TuiDialog(
            onDismissRequest = onDismissRequest,
            modifier = Modifier.width(width).background(TuiTheme.colorScheme.surfaceContainer),
        ) { content() }
    })
}
