package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle

@Composable
public actual fun InteractionOption(
    label: String,
    description: String,
    columns: Int,
    selected: Boolean,
    enabled: Boolean,
    multiSelect: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    val indicator = if (multiSelect) {
        if (selected) "☑" else "☐"
    } else {
        if (selected) "●" else "○"
    }
    TuiButton(
        label = "$indicator $label",
        enabled = enabled,
        focusRequester = focusRequester,
        onClick = onClick,
    )
    description.takeIf(String::isNotBlank)?.let {
        InteractionText("  $it", columns, TextStyle.Dim)
    }
}

@Composable
public actual fun InteractionFreeForm(
    ownerKey: Any,
    inputId: String,
    text: String,
    columns: Int,
    focusRequester: FocusRequester,
    enabled: Boolean,
    isSecret: Boolean,
    onValueChanged: (String) -> Unit,
    onSubmitted: () -> Unit,
) {
    val input = remember(ownerKey, inputId) {
        TextInputState(TextInputValue(text = text, cursorOffset = text.length))
    }
    LaunchedEffect(input, text) {
        if (input.value.text != text) {
            input.reset(TextInputValue(text = text, cursorOffset = text.length))
        }
    }
    if (isSecret) DisposableEffect(input) { onDispose { input.reset() } }
    val value = input.value
    // Keep raw edits in the input state; only the layout gets the offset-preserving mask.
    val display = if (isSecret) value.copy(text = "*".repeat(value.text.length)) else value
    TextInput(
        state = input,
        layout = TextInputLayout.create(
            value = display,
            width = columns,
            firstLinePrefix = "  > ",
            continuationLinePrefix = "    ",
            softWrap = false,
        ).withViewportRows(1),
        focusRequester = focusRequester,
        enabled = enabled,
        multiline = false,
        onValueChanged = { value -> onValueChanged(value.text) },
        onKeyEvent = { event ->
            if (
                event.key.equals("Enter", ignoreCase = true) &&
                !event.alt && !event.ctrl && !event.shift &&
                input.value.text.isNotBlank()
            ) {
                onSubmitted()
                true
            } else {
                false
            }
        },
    )
}

@Composable
public actual fun InteractionText(value: String, columns: Int, textStyle: TextStyle, color: Color) {
    value.wrapToTerminalWidth(columns.coerceAtLeast(1)).forEach { line ->
        Text(value = line, textStyle = textStyle, color = color)
    }
}
