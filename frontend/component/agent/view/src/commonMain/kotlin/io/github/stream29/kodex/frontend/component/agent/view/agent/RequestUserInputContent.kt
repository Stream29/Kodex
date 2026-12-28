package io.github.stream29.kodex.frontend.component.agent.view.agent

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.frontend.component.agent.contract.*
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.historyindex.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal data class AskIdentity(
    val owner: RequestUserInputViewModel, val askId: AskId, val revertClock: RevertClock, val instanceId: Long,
)

internal class AgentPageAskSession {
    var lastMounted: AskIdentity? = null
    var allowComposerAutoFocus = true
}

internal val LocalAgentPageAskSession = staticCompositionLocalOf<AgentPageAskSession?> { null }

internal fun RequestUserInputState.Pending.nextFocus(index: Int): UserInputFocusTarget? {
    if (!canEdit || !hasValidAnswer(index)) return null
    if (canSubmit) return UserInputFocusTarget.Submit
    val next = (index + 1..arguments.questions.lastIndex).firstOrNull { !hasValidAnswer(it) }
        ?: (0 until index).firstOrNull { !hasValidAnswer(it) }
    return next?.let { questionFocus(it) }
}

@Composable
public actual fun RequestUserInputContent(
    viewModel: RequestUserInputViewModel, state: RequestUserInputState.Pending, renderer: UserInputRenderer,
) {
    key(viewModel, state.askId, state.expectedRevertClock, state.instanceId) {
        val scope = rememberCoroutineScope()
        val questions = state.arguments.questions
        val session = LocalAgentPageAskSession.current
        val identity = remember { AskIdentity(viewModel, state.askId, state.expectedRevertClock, state.instanceId) }
        val initialFocus = remember(session) {
            if (session?.lastMounted != identity && state.canEdit && questions.isNotEmpty()) state.questionFocus(0) else null
        }
        SideEffect { session?.lastMounted = identity }
        fun currentDraft(): RequestUserInputState.Pending? =
            (viewModel.state.value as? RequestUserInputState.Pending)?.takeIf {
                it.askId == identity.askId && it.expectedRevertClock == identity.revertClock &&
                    it.instanceId == identity.instanceId && it.canEdit
            }
        renderer.Frame(state.askId, state.instanceId, questions.size, initialFocus, { currentDraft()?.revision }) { controls ->
            questions.forEachIndexed { index, question ->
                RequestUserInputQuestionContent(
                    question, state.answers[question.id], controls.question(index, question.id), state.canEdit,
                    onSelectOption = { label ->
                        currentDraft() != null && viewModel.selectOption(state.askId, question.id, label).also {
                            if (it && !question.isMultiSelect) currentDraft()?.nextFocus(index)?.let(controls::requestFocus)
                        }
                    },
                    onSelectOther = {
                        currentDraft() != null && viewModel.selectOther(state.askId, question.id).also {
                            if (it) {
                                val updated = currentDraft()?.answers?.get(question.id)
                                if (updated.isOtherSelected) controls.requestFocus(UserInputFocusTarget.FreeForm(index))
                            }
                        }
                    },
                    onSelectSkip = {
                        currentDraft() != null && viewModel.selectSkip(state.askId, question.id).also { admitted ->
                            if (admitted) {
                                val updated = currentDraft() ?: return@also
                                val draft = updated.answers[question.id]
                                when {
                                    draft == RequestUserInputDraftAnswer.Skipped ->
                                        updated.nextFocus(index)?.let(controls::requestFocus)
                                    draft == null && question.options.isNullOrEmpty() ->
                                        controls.requestFocus(UserInputFocusTarget.FreeForm(index))
                                }
                            }
                        }
                    },
                    onFreeFormChanged = { currentDraft() != null && viewModel.updateFreeForm(state.askId, question.id, it) },
                    onFreeFormSubmitted = {
                        val current = currentDraft()
                        if (current != null && question.showsFreeForm(current.answers[question.id])) {
                            current.nextFocus(index)?.let(controls::requestFocus)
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
                if (state.canSubmit && currentDraft()?.revision == state.revision) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { viewModel.submit(state.askId, state.revision) }
                }
            }
        }
    }
}

private fun RequestUserInputState.Pending.questionFocus(index: Int): UserInputFocusTarget {
    val question = arguments.questions[index]
    return if (question.showsFreeForm(answers[question.id])) {
        UserInputFocusTarget.FreeForm(index)
    } else UserInputFocusTarget.Option(index)
}

private fun RequestUserInputQuestion.showsFreeForm(draft: RequestUserInputDraftAnswer?): Boolean =
    (options.isNullOrEmpty() && draft != RequestUserInputDraftAnswer.Skipped) || draft.isOtherSelected

private fun hostActionLabel(
    baseLabel: String,
    fallbackLabel: String,
    declaredLabels: Set<String>,
): String {
    if (baseLabel !in declaredLabels) return baseLabel
    if (fallbackLabel !in declaredLabels) return fallbackLabel
    var suffix = 2
    while ("$fallbackLabel ($suffix)" in declaredLabels) {
        suffix += 1
    }
    return "$fallbackLabel ($suffix)"
}

@Composable
public actual fun RequestUserInputQuestionContent(
    question: RequestUserInputQuestion, draft: RequestUserInputDraftAnswer?,
    renderer: UserInputQuestionRenderer, enabled: Boolean,
    onSelectOption: (String) -> Boolean, onSelectOther: () -> Boolean,
    onSelectSkip: () -> Boolean,
    onFreeFormChanged: (String) -> Boolean, onFreeFormSubmitted: () -> Unit,
) {
    val options = question.options.orEmpty()
    val declaredLabels = options.mapTo(mutableSetOf()) { it.label }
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
        renderer.Option(
            hostActionLabel("Other", "Other (write in)", declaredLabels),
            "",
            draft.isOtherSelected,
            enabled,
            question.isMultiSelect,
            first = false,
        ) {
            onSelectOther()
        }
    }
    renderer.Option(
        hostActionLabel("Skip", "Skip this question", declaredLabels),
        "",
        draft == RequestUserInputDraftAnswer.Skipped,
        enabled,
        options.isEmpty() || question.isMultiSelect,
        first = options.isEmpty(),
    ) {
        onSelectSkip()
    }
    if (question.showsFreeForm(draft)) {
        renderer.FreeForm(
            draft.freeFormText,
            enabled,
            question.isSecret,
            onFreeFormChanged,
            onFreeFormSubmitted,
        )
    }
}
