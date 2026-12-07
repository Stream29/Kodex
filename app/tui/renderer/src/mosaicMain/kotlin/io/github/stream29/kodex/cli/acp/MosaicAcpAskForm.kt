package io.github.stream29.kodex.cli.acp

import androidx.compose.runtime.*
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.app.acp.*
import io.github.stream29.kodex.cli.components.*
import io.github.stream29.kodex.cli.settings.maskPassword

@Composable
internal fun MosaicAcpAskForm(
    model: AcpAskUserViewModel,
    state: AcpAskUserState.Pending,
    columns: Int,
    rows: Int,
    online: Boolean,
) {
    key(model, state.askId) {
        val enabled = state.submission != AcpAskUserSubmission.Submitting
        val submitFocus = remember { FocusRequester() }
        Column(Modifier.fillMaxWidth().height(rows).verticalScroll(rememberScrollState())) {
            InteractionText("Ask User", columns, TextStyle.Bold)
            state.questions.forEachIndexed { position, question ->
                key(question.id) {
                    val options = question.options.orEmpty()
                    val answer = state.answers[question.id]
                    val freeText = answer?.otherText
                    val updateText: (String) -> Unit = { model.setOtherText(state.askId, question.id, it) }
                    if (question.header.isNotBlank() && question.header != question.question) {
                        InteractionText(question.header, columns, TextStyle.Bold)
                    }
                    InteractionText(question.question, columns, TextStyle.Bold)
                    if (question.isMultiSelect && options.isNotEmpty()) {
                        InteractionText("Select all that apply", columns, TextStyle.Dim)
                    }
                    options.forEachIndexed { optionIndex, option ->
                        key(option.label) {
                            InteractionOption(
                                option.label,
                                option.description,
                                selected = option.label in answer?.selectedOptions.orEmpty(),
                                columns = columns,
                                enabled = enabled,
                                autoFocus = position == 0 && optionIndex == 0 && freeText == null,
                            ) { model.selectOption(state.askId, question.id, option.label) }
                        }
                    }
                    if (options.isNotEmpty() && question.allowsOtherAnswer) {
                        InteractionOption("Other", "", columns, selected = freeText != null, enabled = enabled) {
                            model.selectOther(state.askId, question.id)
                        }
                    }
                    if (options.isEmpty() || (question.allowsOtherAnswer && freeText != null)) {
                        val focus = remember { FocusRequester() }
                        val autoFocus = options.isEmpty() && position == 0
                        LaunchedEffect(focus) {
                            if (enabled && options.isNotEmpty() && freeText.isNullOrEmpty()) {
                                repeat(3) {
                                    withFrameNanos {}
                                    if (focus.requestFocus()) return@LaunchedEffect
                                }
                            }
                        }
                        val finishEditing: () -> Unit = { submitFocus.requestFocus() }
                        if (question.isSecret) {
                            AcpSecretAnswer(freeText.orEmpty(), columns, focus, enabled, autoFocus, updateText, finishEditing)
                        } else {
                            InteractionFreeForm(
                                state.askId, question.id, freeText.orEmpty(), columns, autoFocus, focus,
                                focusOnPlacement = false, enabled = enabled,
                                onValueChanged = updateText, onSubmitted = finishEditing, onFocusRequested = {},
                            )
                        }
                    }
                }
            }
            (state.submission as? AcpAskUserSubmission.Failed)?.let {
                AcpHistoryMarkerText(it.message, failed = true)
            }
            if (!online) {
                InteractionText("Submit to save your answers. The session resumes when the environment reconnects.", columns, TextStyle.Dim)
            }
            TuiButton(
                if (state.submission == AcpAskUserSubmission.Submitting) "Submitting answer…" else "Submit answer",
                enabled = enabled && state.canSubmit,
                focusRequester = submitFocus,
                onClick = { model.submit(state.askId, state.revision) },
            )
        }
    }
}

@Composable
private fun AcpSecretAnswer(
    text: String,
    columns: Int,
    focus: FocusRequester,
    enabled: Boolean,
    autoFocus: Boolean,
    onChange: (String) -> Unit,
    onEnter: () -> Unit,
) {
    val input = remember { TextInputState(TextInputValue(text, text.length)) }
    LaunchedEffect(input, text) {
        if (input.value.text != text) input.reset(TextInputValue(text, text.length))
    }
    DisposableEffect(input) { onDispose { input.reset() } }
    TextInput(
        state = input,
        modifier = Modifier.fillMaxWidth(),
        layout = TextInputLayout.create(
            maskPassword(input.value), columns, firstLinePrefix = "  > ", continuationLinePrefix = "    ",
        ),
        focusRequester = focus,
        autoFocus = autoFocus,
        enabled = enabled,
        onValueChanged = { onChange(it.text) },
        onKeyEvent = { event ->
            if (!event.alt && !event.ctrl && !event.shift && event.key == "Enter" && input.value.text.isNotBlank()) {
                onEnter()
                true
            } else false
        },
    )
}
