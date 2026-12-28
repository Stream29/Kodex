package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import com.jakewharton.mosaic.LocalTerminalState
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.SubcomposeLayout
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.app.terminalClipboardControlSequence
import io.github.stream29.kodex.app.tui.components.TextInput
import io.github.stream29.kodex.app.tui.components.TextInputLayout
import io.github.stream29.kodex.app.tui.components.TextInputState
import io.github.stream29.kodex.app.tui.components.TextInputValue
import io.github.stream29.kodex.app.tui.components.TuiTheme

internal class MosaicAccessSettingsRenderer(override val fields: SettingsRenderer) : AccessSettingsRenderer {
    override val hasPasskeyRegistration = false
    override suspend fun registerPasskey(label: String): Unit = error("Browser registration is unavailable.")

    @Composable
    override fun CopyableText(value: String, copyLabel: String) {
        MosaicCopyableText(fields, value, copyLabel)
    }

    @Composable
    override fun RenderPasswordField(
        label: String, value: String, autoFocus: Boolean, readOnly: Boolean,
        isReadOnly: () -> Boolean, onChange: (String) -> Unit,
    ) {
        MosaicPasswordField(label, value, autoFocus, readOnly, onChange, isReadOnly = isReadOnly)
    }
}

@Composable
internal fun MosaicPasswordField(
    label: String, value: String, autoFocus: Boolean, readOnly: Boolean, onChange: (String) -> Unit,
    isReadOnly: () -> Boolean = { readOnly },
) {
    key(label) {
        val state = remember { TextInputState(TextInputValue(value)) }
        val focus = remember { FocusRequester() }
        val columns = LocalTerminalState.current.size.columns.coerceAtLeast(1)
        LaunchedEffect(value) {
            if (state.value.text != value) state.reset(TextInputValue(value))
        }
        DisposableEffect(state) { onDispose { state.reset() } }
        val fieldBg = if (!readOnly) {
            TuiTheme.colorScheme.surfaceContainerHighest
        } else {
            TuiTheme.colorScheme.surfaceContainerHigh
        }
        Column(Modifier.fillMaxWidth()) {
            UiText(label, UiTextRole.Supporting)
            SubcomposeLayout(Modifier.fillMaxWidth().background(fieldBg)) { constraints ->
                val width = minOf(constraints.maxWidth, columns).coerceAtLeast(1)
                val nodes = subcompose(label) {
                    // Preserve UTF-16 offsets for selection and cursor movement without drawing plaintext.
                    TextInput(
                        state, TextInputLayout.create(maskPassword(state.value), width, firstLinePrefix = "│ "),
                        Modifier.fillMaxWidth(),
                        focusRequester = focus,
                        autoFocus = autoFocus,
                        readOnly = readOnly,
                        isReadOnly = isReadOnly,
                        multiline = false,
                        onValueChanged = { onChange(it.text) },
                    )
                    LaunchedEffect(autoFocus, focus) {
                        if (autoFocus) {
                            withFrameNanos { }
                            focus.requestFocus()
                        }
                    }
                }.map { it.measure(constraints) }
                layout(nodes.maxOfOrNull { it.width } ?: 0, nodes.maxOfOrNull { it.height } ?: 0) {
                    nodes.forEach { it.place(0, 0) }
                }
            }
        }
    }
}

@Composable
internal fun MosaicCopyableText(fields: SettingsRenderer, value: String, copyLabel: String) {
    UiProse(value.map { if (it.isISOControl()) '\uFFFD' else it }.joinToString(""))
    // OSC 52 is sent only in response to a direct user copy action. Never print the text itself.
    fields.Action(copyLabel, { print(terminalClipboardControlSequence(value)) }, true, false, UiActionRole.Normal)
}

internal fun maskPassword(value: TextInputValue): TextInputValue = value.copy(text = "*".repeat(value.text.length))
