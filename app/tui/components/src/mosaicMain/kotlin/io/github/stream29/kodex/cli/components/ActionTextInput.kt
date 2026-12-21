package io.github.stream29.kodex.cli.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.modifier.Modifier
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
    val latestReadOnly = rememberUpdatedState(readOnly)
    val latestIsReadOnly = rememberUpdatedState(isReadOnly)
    val latestOnSubmit = rememberUpdatedState(onSubmit)
    val latestOnValueChanged = rememberUpdatedState(onValueChanged)
    val latestSubmitKey = rememberUpdatedState(submitKey)
    val latestMultiline = rememberUpdatedState(multiline)
    fun isLocked(): Boolean = latestReadOnly.value || latestIsReadOnly.value()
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
        onKeyEvent = { event ->
            when {
                event.key != "Enter" || event.alt -> false
                isLocked() -> true
                !event.shift && event.ctrl == (latestSubmitKey.value == SubmitKey.CtrlEnter) -> {
                    latestOnSubmit.value()
                    true
                }
                !event.ctrl && event.shift == (latestSubmitKey.value == SubmitKey.Enter) -> {
                    if (latestMultiline.value && state.edit(TextInputEdit.Insert("\n"))) {
                        latestOnValueChanged.value?.invoke(state.value)
                    }
                    true
                }
                else -> false
            }
        },
    )
}
