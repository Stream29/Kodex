package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.app.acp.AcpAskUserState
import io.github.stream29.kodex.app.acp.AcpAskUserSubmission
import io.github.stream29.kodex.app.acp.AcpAskUserViewModel
import io.github.stream29.kodex.app.acp.acpAnsweredQuestions
import io.github.stream29.kodex.app.acp.allowsOtherAnswer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextInput
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiEditorFocus
import io.github.stream29.kodex.app.ui.rememberUiEditorFocusHandle
import io.github.stream29.kodex.cli.history.HistoryFormValueKind
import io.github.stream29.kodex.cli.history.RequestUserInputHistoryRowModel
import io.github.stream29.kodex.cli.history.RequestUserInputHistoryRowRole

@Composable
internal fun AcpAskUserForm(
    model: AcpAskUserViewModel,
    state: AcpAskUserState.Pending,
    modifier: Modifier,
    online: Boolean,
) = key(state.askId) {
    val submitting = state.submission == AcpAskUserSubmission.Submitting
    val enabled = !submitting
    val form = rememberComposeHistoryFormRenderer()
    Surface(
        modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.questions.forEachIndexed { index, question ->
                key(question.id) {
                    val answer = state.answers[question.id]
                    val options = question.options.orEmpty()
                    val otherSelected = answer?.otherText != null
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (question.header.isNotBlank() && question.header != question.question) {
                            form.Row(RequestUserInputHistoryRowModel(question.header, RequestUserInputHistoryRowRole.Header))
                        }
                        form.Row(RequestUserInputHistoryRowModel(question.question, RequestUserInputHistoryRowRole.Body))
                        if (question.isMultiSelect && options.isNotEmpty()) {
                            UiText("Select one or more", UiTextRole.Supporting)
                        }
                        options.forEachIndexed { optionIndex, option ->
                            UserInputChoiceRow(
                                label = option.label,
                                description = option.description,
                                selected = option.label in answer?.selectedOptions.orEmpty(),
                                enabled = enabled,
                                onClick = { model.selectOption(state.askId, question.id, option.label) },
                                modifier = if (index == 0 && optionIndex == 0)
                                    rememberInitialFocusModifier(!otherSelected, enabled) else Modifier,
                                multiSelect = question.isMultiSelect,
                            )
                        }
                        if (options.isNotEmpty() && question.allowsOtherAnswer) {
                            UserInputChoiceRow(
                                label = "Other", description = "", selected = otherSelected, enabled = enabled,
                                onClick = { model.selectOther(state.askId, question.id) }, multiSelect = question.isMultiSelect,
                            )
                        }
                        if (options.isEmpty() || otherSelected) {
                            val label = if (options.isEmpty()) "Answer for ${question.id}" else "Custom answer for ${question.id}"
                            val text = answer?.otherText.orEmpty()
                            val initialFreeText = index == 0 && options.isEmpty()
                            val change: (String) -> Unit = { model.setOtherText(state.askId, question.id, it) }
                            if (question.isSecret) {
                                OutlinedTextField(
                                    value = text, onValueChange = change,
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label }
                                        .then(rememberInitialFocusModifier(initialFreeText || otherSelected, enabled)),
                                    enabled = enabled, singleLine = true, label = { Text(label) },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                )
                            } else {
                                val focus = rememberUiEditorFocusHandle()
                                WithUiEditorFocus(focus) {
                                    UiTextInput(text, change, label = label, enabled = enabled, autoFocus = initialFreeText)
                                }
                                // The editor is mounted when Other is selected, not on every draft revision.
                                LaunchedEffect(focus) {
                                    if (!enabled || options.isEmpty() || focus.requestFocus()) return@LaunchedEffect
                                    repeat(3) {
                                        withFrameNanos {}
                                        if (focus.requestFocus()) return@LaunchedEffect
                                    }
                                }
                            }
                        }
                    }
                }
            }
            (state.submission as? AcpAskUserSubmission.Failed)?.let { UiText(it.message, UiTextRole.Error) }
            if (!online) {
                UiText("Submit to save your answers. The session resumes when the environment reconnects.", UiTextRole.Supporting)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                CompactSubmitAction(
                    when {
                        submitting -> "Submitting…"
                        state.questions.size == 1 -> "Submit answer"
                        else -> "Submit answers"
                    },
                    enabled = enabled && state.canSubmit,
                ) { model.submit(state.askId, state.revision) }
            }
        }
    }
}

@Composable
internal fun AcpAnsweredForm(entry: AcpAskUserEntry) {
    val renderer = ComposeAnsweredQuestionHistoryFormRenderer
    val questions = acpAnsweredQuestions(entry)
    renderer.Frame {
        questions.forEachIndexed { questionIndex, question ->
            if (question.header.isNotBlank() && question.header != question.question) {
                renderer.Row(RequestUserInputHistoryRowModel(question.header, RequestUserInputHistoryRowRole.Header))
            }
            renderer.Row(RequestUserInputHistoryRowModel(question.question, RequestUserInputHistoryRowRole.Body))
            val hasOptions = entry.arguments.questions.getOrNull(questionIndex)?.options.orEmpty().isNotEmpty()
            question.answers.forEach { answer ->
                val kind = if (!hasOptions || answer.isOther || answer.isSecret) HistoryFormValueKind.FreeText
                    else HistoryFormValueKind.SelectedOption
                renderer.Row(RequestUserInputHistoryRowModel(answer.label, RequestUserInputHistoryRowRole.Body, kind))
                answer.description?.takeIf { it.isNotBlank() && !answer.isSecret }?.let {
                    renderer.Row(RequestUserInputHistoryRowModel(it, RequestUserInputHistoryRowRole.Supporting, HistoryFormValueKind.OptionDescription))
                }
            }
        }
    }
}
