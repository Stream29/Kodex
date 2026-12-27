@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.widgets.ui

import androidx.compose.runtime.*
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SubmitKey

@Composable
public actual fun UiTextInput(
    text: String,
    onChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    autoFocus: Boolean,
    readOnly: Boolean,
    isReadOnly: () -> Boolean,
    onSubmit: () -> Unit,
) {
    val input = remember { TextInputCursorState(text) }
    val cursor = input.project(text, enabled)
    UiEditor(
        text = text,
        cursorOffset = cursor,
        onChange = { value, offset ->
            if (input.observe(value, offset)) onChange(value)
            null
        },
        onSubmit = { _, _ -> onSubmit() },
        label = label,
        enabled = enabled,
        autoFocus = autoFocus,
        readOnly = readOnly,
        isReadOnly = isReadOnly,
        multiline = false,
        maximumLines = 1,
    )
}

public actual fun SubmitKey.matchEnter(ctrl: Boolean, shift: Boolean): EnterMatch = when {
    !shift && ctrl == (this == SubmitKey.CtrlEnter) -> EnterMatch.Submit
    !ctrl && shift == (newLineKey == NewLineKey.ShiftEnter) -> EnterMatch.NewLine
    else -> EnterMatch.Unmatched
}

public actual fun collapseSingleLineBreaks(text: String): String {
    if ('\n' !in text && '\r' !in text) return text
    return collapseSingleLineBreaks(text, text.length).first
}

public actual fun collapseSingleLineBreaks(text: String, cursorOffset: Int): Pair<String, Int> {
    val safeCursor = cursorOffset.coerceIn(0, text.length)
    if ('\n' !in text && '\r' !in text) return text to safeCursor
    var firstContent = 0
    while (firstContent < text.length && (text[firstContent] == '\n' || text[firstContent] == '\r')) {
        firstContent++
    }
    var lastContent = text.length
    while (lastContent > firstContent && (text[lastContent - 1] == '\n' || text[lastContent - 1] == '\r')) {
        lastContent--
    }
    if (firstContent >= lastContent) return "" to 0
    val result = StringBuilder(lastContent - firstContent)
    var newCursor = 0
    var pendingBreak = false
    for (index in firstContent until lastContent) {
        val character = text[index]
        if (character == '\n' || character == '\r') {
            if (index == safeCursor) newCursor = result.length
            pendingBreak = true
        } else {
            if (pendingBreak) {
                result.append(' ')
                pendingBreak = false
            }
            if (index == safeCursor) newCursor = result.length
            result.append(character)
        }
    }
    if (safeCursor >= lastContent) newCursor = result.length
    return result.toString() to newCursor
}

/** Cursor and event fingerprints only; the owner's text is always what the field renders. */
public actual class TextInputCursorState actual constructor(initialText: String) {
    private var cursor by mutableIntStateOf(initialText.length)
    private var externalText = initialText
    private var observedText = initialText

    public actual fun project(text: String, enabled: Boolean): Int {
        if (text != externalText) {
            externalText = text
            observedText = text
        }
        if (!enabled) observedText = text
        return cursor.coerceIn(0, text.length)
    }

    public actual fun observe(text: String, cursor: Int): Boolean {
        this.cursor = cursor.coerceIn(0, text.length)
        if (text == observedText) return false
        observedText = text
        return true
    }
}
