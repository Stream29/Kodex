package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiCodeBlock
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProgressBar
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiSplitActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTheme

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.cli.settings.SubmitKey

internal object BrowserUiRenderer : UiRenderer {
    @Composable
    override fun UiTheme(content: @Composable () -> Unit): Unit =
        BrowserUiTheme(content)

    @Composable
    override fun UiColumn(content: @Composable () -> Unit): Unit =
        BrowserUiColumn(content)

    @Composable
    override fun UiActions(content: @Composable () -> Unit): Unit =
        BrowserUiActions(content)

    @Composable
    override fun UiSplitActions(
        leading: @Composable () -> Unit,
        trailing: @Composable () -> Unit,
    ): Unit = BrowserUiSplitActions(leading, trailing)

    @Composable
    override fun UiText(text: String, role: UiTextRole, maximumLines: Int): Unit =
        BrowserUiText(text, role, maximumLines)

    @Composable
    override fun UiProse(text: String, role: UiTextRole): Unit =
        BrowserUiProse(text, role)

    @Composable
    override fun UiCodeBlock(text: String, role: UiTextRole): Unit =
        BrowserUiCodeBlock(text, role)

    @Composable
    override fun UiProgressBar(
        label: String,
        valueText: String,
        fraction: Float,
        tone: UiBadgeTone,
    ): Unit = BrowserUiProgressBar(label, valueText, fraction, tone)

    @Composable
    override fun UiAction(label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole): Unit =
        BrowserUiAction(label, onClick, enabled, autoFocus, role)

    @Composable
    override fun UiEditor(text: String, cursorOffset: Int, onChange: (String, Int) -> Long?, onSubmit: (text: String, cursorOffset: Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?, isReadOnly: () -> Boolean): Unit =
        BrowserUiEditor(text, cursorOffset, onChange, onSubmit, label, enabled, readOnly, autoFocus, multiline, maximumLines, submitKey, revision, isReadOnly)
}
