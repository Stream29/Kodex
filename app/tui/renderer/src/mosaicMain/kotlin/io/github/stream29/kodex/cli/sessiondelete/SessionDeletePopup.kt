package io.github.stream29.kodex.cli.sessiondelete

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.app.sessiondelete.SessionDeleteContent
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel
import io.github.stream29.kodex.app.ui.MosaicUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.cli.components.TuiDialog
import io.github.stream29.kodex.cli.components.TuiTheme

@Composable
internal fun BoxScope.SessionDeletePopup(
    viewModel: SessionDeleteViewModel,
    onDismissRequest: () -> Unit,
    onResult: (Boolean) -> Unit,
    onFailure: (Throwable) -> Unit = { throw it },
) {
    SessionDeleteContent(viewModel, onDismissRequest, onResult, onFailure, frame = { content ->
        TuiDialog(
            onDismissRequest = onDismissRequest,
            modifier = Modifier.width(52).background(TuiTheme.colorScheme.surfaceContainer),
        ) { WithUiRenderer(DeleteDialogTextRenderer, content) }
    })
}

private object DeleteDialogTextRenderer : UiRenderer by MosaicUiRenderer {
    @Composable
    override fun UiText(text: String, role: UiTextRole, maximumLines: Int) {
        MosaicUiRenderer.UiProse(text, role)
    }
}
