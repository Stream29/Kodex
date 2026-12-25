package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
import io.github.stream29.kodex.frontend.component.widgets.ui.EnterMatch
import io.github.stream29.kodex.frontend.component.widgets.ui.matchEnter
import io.github.stream29.kodex.cli.settings.SubmitKey

public actual val LocalTextInputFocusRequester: ProvidableCompositionLocal<FocusRequester?> =
    staticCompositionLocalOf { null }

@Composable
public actual fun ActionTextInput(
    state: TextInputState,
    layout: TextInputLayout,
    submitKey: SubmitKey,
    onSubmit: () -> Unit,
    onValueChanged: ((TextInputValue) -> Unit)?,
    enabled: Boolean,
    readOnly: Boolean,
    autoFocus: Boolean,
    multiline: Boolean,
    focusRequester: FocusRequester?,
    isReadOnly: () -> Boolean,
) {
    TextInput(
        state = state,
        layout = layout,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        readOnly = readOnly,
        multiline = multiline,
        autoFocus = autoFocus,
        focusRequester = focusRequester,
        onValueChanged = onValueChanged,
        isReadOnly = isReadOnly,
        onKeyEvent = handle@{ event ->
            if (event.key != "Enter" || event.alt) return@handle false
            if (readOnly || isReadOnly()) return@handle true
            when (submitKey.matchEnter(event.ctrl, event.shift)) {
                EnterMatch.Submit -> {
                    onSubmit()
                    true
                }
                EnterMatch.NewLine -> {
                    if (multiline && state.edit(TextInputEdit.Insert("\n"))) {
                        onValueChanged?.invoke(state.value)
                    }
                    true
                }
                EnterMatch.Unmatched -> false
            }
        },
    )
}
