package io.github.stream29.kodex.cli.agent

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.launch

@Composable
public actual fun RequestUserInputContent(
    viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending, renderer: UserInputRenderer,
) {
    key(viewModel, state.askId) {
        val scope = rememberCoroutineScope()
        val submitting = state.submission is RequestUserInputSubmissionState.Submitting
        val questions = state.arguments.questions
        val initialFocus = if (state.canEdit && questions.isNotEmpty()) state.questionFocus(0) else null
        renderer.Frame(state.askId, questions.size, initialFocus) { controls ->
            fun currentDraft(): RequestUserInputState.Pending? =
                (viewModel.state.value as? RequestUserInputState.Pending)?.takeIf {
                    it.askId == state.askId && it.canEdit
                }

            fun advanceFocus(index: Int, current: RequestUserInputState.Pending) {
                when {
                    index + 1 < questions.size -> controls.requestFocus(current.questionFocus(index + 1))
                    current.canSubmit -> controls.requestFocus(UserInputFocusTarget.Submit)
                }
            }

            questions.forEachIndexed { index, question ->
                RequestUserInputQuestionContent(
                    question, state.answers[question.id], controls.question(index, question.id), state.canEdit,
                    onSelectOption = { label ->
                        viewModel.selectOption(state.askId, question.id, label).also {
                            if (it && !question.isMultiSelect) currentDraft()?.let { current -> advanceFocus(index, current) }
                        }
                    },
                    onSelectOther = {
                        viewModel.selectOther(state.askId, question.id).also {
                            if (it) {
                                val updated = currentDraft()?.answers?.get(question.id)
                                if (updated.isOtherSelected) controls.requestFocus(UserInputFocusTarget.FreeForm(index))
                            }
                        }
                    },
                    onFreeFormChanged = { viewModel.updateFreeForm(state.askId, question.id, it) },
                    onFreeFormSubmitted = {
                        val current = currentDraft()
                        if (current != null && current.answers[question.id].freeFormText.isNotBlank()) {
                            advanceFocus(index, current)
                        }
                    },
                )
            }
            (state.submission as? RequestUserInputSubmissionState.Failed)?.let {
                controls.Failure(it.message)
            }
            val label = when (state.submission) {
                is RequestUserInputSubmissionState.Submitting -> "Submitting…"
                is RequestUserInputSubmissionState.Accepted -> "Submitted"
                else -> "Submit"
            }
            controls.Submit(label, state.canSubmit) {
                if (state.canSubmit) scope.launch { viewModel.submit(state.askId, state.revision) }
            }
        }
    }
}

private fun RequestUserInputState.Pending.questionFocus(index: Int): UserInputFocusTarget {
    val question = arguments.questions[index]
    return if (question.options.isNullOrEmpty() || answers[question.id].isOtherSelected) {
        UserInputFocusTarget.FreeForm(index)
    } else UserInputFocusTarget.Option(index)
}

@Composable
public actual fun RequestUserInputQuestionContent(
    question: RequestUserInputQuestion, draft: RequestUserInputDraftAnswer?,
    renderer: UserInputQuestionRenderer, enabled: Boolean,
    onSelectOption: (String) -> Boolean, onSelectOther: () -> Boolean,
    onFreeFormChanged: (String) -> Boolean, onFreeFormSubmitted: () -> Unit,
) {
    val options = question.options.orEmpty()
    renderer.Header(if (question.header.isBlank()) question.question else "${question.header}: ${question.question}")
    options.forEachIndexed { index, option ->
        renderer.Option(
            option.label,
            option.description,
            draft.isOptionSelected(option.label),
            enabled,
            question.isMultiSelect,
            index == 0,
        ) { onSelectOption(option.label) }
    }
    if (options.isNotEmpty()) {
        renderer.Option("Other", "", draft.isOtherSelected, enabled, question.isMultiSelect, first = false) {
            onSelectOther()
        }
    }
    if (options.isEmpty() || draft.isOtherSelected) {
        renderer.FreeForm(
            draft.freeFormText,
            enabled,
            question.isSecret,
            onFreeFormChanged,
            onFreeFormSubmitted,
        )
    }
}
