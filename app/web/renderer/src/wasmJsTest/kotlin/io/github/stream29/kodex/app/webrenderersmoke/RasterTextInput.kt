package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import io.github.stream29.kodex.app.ui.BindUiEditorFocus
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.sanitizeSingleLineText
import io.github.stream29.kodex.cli.settings.SubmitKey

/** Raster leaf only: keeps shared form callbacks testable, not evidence for native input or focus. */
internal object RasterUiRenderer : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String,
        cursorOffset: Int,
        onChange: (String, Int) -> Long?,
        onSubmit: (text: String, cursorOffset: Int) -> Unit,
        label: String,
        enabled: Boolean,
        readOnly: Boolean,
        autoFocus: Boolean,
        multiline: Boolean,
        maximumLines: Int,
        submitKey: SubmitKey,
        revision: Long?,
    ) {
        if (multiline) {
            BrowserUiRenderer.UiEditor(
                text, cursorOffset, onChange, onSubmit, label, enabled,
                readOnly, autoFocus, multiline, maximumLines, submitKey, revision,
            )
            return
        }
        val focus = remember { FocusRequester() }
        BindUiEditorFocus {
            if (!enabled) false else try { focus.requestFocus() } catch (_: IllegalStateException) { false }
        }
        OutlinedTextField(
            value = text,
            onValueChange = { updated ->
                if (enabled && !readOnly) {
                    val sanitized = sanitizeSingleLineText(updated, updated.length)
                    onChange(sanitized.first, sanitized.second)
                }
            },
            label = if (label.isEmpty()) null else ({ Text(label) }),
            enabled = enabled,
            readOnly = readOnly,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (enabled && !readOnly) onSubmit(text, text.length) }),
        )
        LaunchedEffect(autoFocus, enabled) { if (autoFocus && enabled) focus.requestFocus() }
    }
}
