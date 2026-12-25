package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.heightIn
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModel
import io.github.stream29.kodex.cli.app.terminalClipboardControlSequence
import io.github.stream29.kodex.app.tui.components.TuiDialog
import io.github.stream29.kodex.app.tui.components.TuiTheme
import io.github.stream29.kodex.app.tui.components.rememberScrollState
import io.github.stream29.kodex.app.tui.components.verticalScroll
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl

@Composable
internal fun BoxScope.OpenAiLoginPopup(
    viewModel: OpenAiLoginViewModel,
    onDismissRequest: () -> Unit,
    openUrl: suspend (String) -> OpenExternalUrlResult = ::openExternalUrl,
) {
    val size = LocalTerminalState.current.size
    val width = (size.columns - 4).coerceIn(1, 72)
    val dialogMaxHeight = (size.rows - 4).coerceAtLeast(minOf(size.rows, 4)).coerceAtLeast(2)
    val maxBodyHeight = (dialogMaxHeight - 1).coerceAtLeast(1)
    OpenAiLoginContent(
        viewModel = viewModel,
        onDismissRequest = onDismissRequest,
        openBrowser = { url ->
            when (val result = openUrl(url)) {
                OpenExternalUrlResult.Started -> true
                is OpenExternalUrlResult.Failed -> error(result.message)
            }
        },
        copyText = { text ->
            print(terminalClipboardControlSequence(text))
            true
        },
    ) { title, dismiss, content ->
        val scroll = rememberScrollState()
        val showScrollbar = scroll.maxValue > 0 && width >= 4
        TuiDialog(
            onDismissRequest = dismiss,
            modifier = Modifier.width(width).background(TuiTheme.colorScheme.surfaceContainer),
        ) {
            Column(Modifier.fillMaxWidth().background(TuiTheme.colorScheme.surfaceContainer)) {
                SettingsHeaderBar(title, scroll)
                Row(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier
                            .width(if (showScrollbar) width - 1 else width)
                            .heightIn(max = maxBodyHeight)
                            .verticalScroll(scroll),
                    ) {
                        content()
                    }
                    if (showScrollbar) {
                        TuiVerticalScrollIndicator(
                            scrollState = scroll,
                            background = TuiTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.width(1).height(scroll.viewportSize.coerceAtLeast(1)),
                        )
                    }
                }
            }
        }
    }
}
