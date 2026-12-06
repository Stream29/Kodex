package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AcpAskUserViewModelImpl(
    parent: CoroutineScope,
    private val submitAnswer: suspend (Int, AcpAskUserAnswer) -> AcpAskUserEntry,
    private val onAnswered: (Int) -> Unit,
) : AcpViewModelOwner(parent), AcpAskUserViewModel {
    private val model = MutableStateFlow<AcpAskUserState>(AcpAskUserState.Idle)
    private var revision = 0L
    override val state = model.asStateFlow()

    fun updatePending(entry: AcpAskUserEntry?) {
        val pending = model.value as? AcpAskUserState.Pending
        val next = entry?.takeIf { it.answer == null }
        if (pending?.askId == next?.askId && pending?.questions == next?.arguments?.questions) return
        model.value = if (next == null) AcpAskUserState.Idle else AcpAskUserState.Pending(
            next.askId, next.arguments.questions, emptyMap(), ++revision, AcpAskUserSubmission.Editing, canSubmit = false,
        )
    }

    override fun selectOption(askId: Int, questionId: String, label: String) = edit(askId, questionId) { question, old ->
        if (question.options?.none { it.label == label } != false) return@edit null
        if (!question.isMultiSelect) AcpAskUserDraftAnswer(setOf(label))
        else old.copy(selectedOptions = if (label in old.selectedOptions) old.selectedOptions - label else old.selectedOptions + label)
    }

    override fun selectOther(askId: Int, questionId: String) = edit(askId, questionId) { question, old ->
        when {
            !question.allowsOtherAnswer -> null
            question.isMultiSelect && !question.options.isNullOrEmpty() ->
                old.copy(otherText = if (old.otherText == null) "" else null)
            old.otherText == null -> AcpAskUserDraftAnswer(otherText = "")
            else -> old
        }
    }

    override fun setOtherText(askId: Int, questionId: String, text: String) = edit(askId, questionId) { question, old ->
        when {
            !question.allowsOtherAnswer -> null
            old.otherText == null && !question.options.isNullOrEmpty() -> null
            else -> old.copy(otherText = text)
        }
    }

    override fun submit(askId: Int, expectedRevision: Long) {
        val pending = editable(askId) ?: return
        if (pending.revision != expectedRevision || !pending.canSubmit) return
        val answers = AcpAskUserAnswer(pending.questions.associate { question ->
            val draft = pending.answers.getValue(question.id)
            val options = question.options.orEmpty().map { it.label }.filter { it in draft.selectedOptions }
            val values = options + listOfNotNull(draft.otherText)
            question.id to AcpAskUserQuestionAnswer(values.distinct())
        })
        val submitting = pending.copy(submission = AcpAskUserSubmission.Submitting, canSubmit = false)
        model.value = submitting
        scope.launch {
            reportAcpFailure({ message ->
                if (model.value === submitting) {
                    model.value = pending.copy(submission = AcpAskUserSubmission.Failed(message))
                }
            }) {
                if (model.value !== submitting) return@reportAcpFailure
                val receipt = submitAnswer(askId, answers)
                ensureActive()
                check(receipt.askId == askId && receipt.answer != null) { "Unexpected ACP answer receipt" }
                if (model.value === submitting) model.value = AcpAskUserState.Idle
                onAnswered(askId)
            }
        }
    }

    private fun editable(askId: Int): AcpAskUserState.Pending? =
        (model.value as? AcpAskUserState.Pending)?.takeIf {
            active && it.askId == askId && it.submission != AcpAskUserSubmission.Submitting
        }

    private inline fun edit(
        askId: Int,
        questionId: String,
        change: (AcpAskUserQuestion, AcpAskUserDraftAnswer) -> AcpAskUserDraftAnswer?,
    ) {
        val pending = editable(askId) ?: return
        val question = pending.questions.firstOrNull { it.id == questionId } ?: return
        val current = pending.answers[questionId] ?: AcpAskUserDraftAnswer()
        val next = change(question, current) ?: return
        if (next == current) return
        val answers = pending.answers + (questionId to next)
        model.value = pending.copy(
            answers = answers,
            revision = ++revision,
            submission = AcpAskUserSubmission.Editing,
            canSubmit = pending.questions.isNotEmpty() && pending.questions.all { item ->
                answers[item.id]?.let { draft ->
                    if (draft.otherText != null) draft.otherText.isNotBlank() else draft.selectedOptions.isNotEmpty()
                } == true
            },
        )
    }
}
