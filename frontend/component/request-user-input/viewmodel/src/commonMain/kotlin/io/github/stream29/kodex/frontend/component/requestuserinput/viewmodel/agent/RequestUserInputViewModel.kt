package io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent


import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputDependencies
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputDraftAnswer
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputSubmissionState
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputViewModel
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createRequestUserInputViewModel(
    dependencies: RequestUserInputDependencies,
    ownerScope: CoroutineScope,
): RequestUserInputViewModel = RequestUserInputViewModelImpl(
    dependencies,
    ownerScope,
).also { view ->
    view.observation = ownerScope.launch {
        try {
            dependencies.askUserUpdates.collect(view::synchronize)
        } finally {
            view.close()
        }
    }
}

/** Revision-bound answer drafts for one Agent's parallel AskUser track. */
internal class RequestUserInputViewModelImpl(
    private val dependencies: RequestUserInputDependencies,
    private val ownerScope: CoroutineScope,
) : RequestUserInputViewModel {
    internal var observation: Job? = null
    private var pendingEntry: AskUserEntry? = null
    private var pendingRevertClock: RevertClock? = null
    private var nextPendingRevision = 0L
    private val mutableState = MutableStateFlow<RequestUserInputState>(RequestUserInputState.Idle)
    private var closed: Boolean = false

    override val state: StateFlow<RequestUserInputState> = mutableState.asStateFlow()

    override fun selectOption(
        askId: AskId,
        questionId: String,
        label: String,
    ): Boolean = edit(askId, questionId) { current, question ->
        if (question.options.orEmpty().none { option -> option.label == label }) return@edit null
        val updatedAnswers = if (question.isMultiSelect) {
            val existing = current.answers[questionId] as? RequestUserInputDraftAnswer.MultiSelect
                ?: RequestUserInputDraftAnswer.MultiSelect()
            val nextLabels = if (label in existing.selectedLabels) {
                existing.selectedLabels - label
            } else {
                existing.selectedLabels + label
            }
            if (nextLabels.isEmpty() && !existing.otherSelected && existing.otherText.isEmpty()) {
                current.answers - questionId
            } else {
                current.answers + (questionId to existing.copy(selectedLabels = nextLabels))
            }
        } else {
            current.answers + (questionId to RequestUserInputDraftAnswer.Option(label))
        }
        current.copy(
            answers = updatedAnswers,
            revision = current.nextRevision(),
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override fun selectOther(
        askId: AskId,
        questionId: String,
    ): Boolean = edit(askId, questionId) { current, question ->
        if (question.options.isNullOrEmpty()) return@edit null
        val answer = current.answers[questionId]
        val updatedAnswers = if (question.isMultiSelect) {
            val existing = answer as? RequestUserInputDraftAnswer.MultiSelect
                ?: RequestUserInputDraftAnswer.MultiSelect()
            val nextOther = !existing.otherSelected
            if (!nextOther && existing.selectedLabels.isEmpty() && existing.otherText.isEmpty()) {
                current.answers - questionId
            } else {
                current.answers + (questionId to existing.copy(otherSelected = nextOther))
            }
        } else {
            if (answer is RequestUserInputDraftAnswer.FreeForm) {
                return@edit if (current.submission is RequestUserInputSubmissionState.Editing) current else current.copy(
                    revision = current.nextRevision(),
                    submission = RequestUserInputSubmissionState.Editing,
                )
            }
            current.answers + (questionId to RequestUserInputDraftAnswer.FreeForm(""))
        }
        current.copy(
            answers = updatedAnswers,
            revision = current.nextRevision(),
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override fun selectSkip(
        askId: AskId,
        questionId: String,
    ): Boolean = edit(askId, questionId) { current, question ->
        val answer = current.answers[questionId]
        val togglesOff = question.isMultiSelect || question.options.isNullOrEmpty()
        val updatedAnswers = if (answer == RequestUserInputDraftAnswer.Skipped) {
            if (!togglesOff) {
                return@edit if (current.submission is RequestUserInputSubmissionState.Editing) {
                    current
                } else {
                    current.copy(
                        revision = current.nextRevision(),
                        submission = RequestUserInputSubmissionState.Editing,
                    )
                }
            }
            current.answers - questionId
        } else {
            current.answers + (questionId to RequestUserInputDraftAnswer.Skipped)
        }
        current.copy(
            answers = updatedAnswers,
            revision = current.nextRevision(),
            submission = RequestUserInputSubmissionState.Editing,
        )
    }

    override fun updateFreeForm(
        askId: AskId,
        questionId: String,
        text: String,
    ): Boolean = edit(askId, questionId) { current, question ->
        val answer = current.answers[questionId]
        if (answer == RequestUserInputDraftAnswer.Skipped) return@edit null
        val hasOptions = question.options.orEmpty().isNotEmpty()
        if (question.isMultiSelect && hasOptions) {
            val existing = answer as? RequestUserInputDraftAnswer.MultiSelect
            if (existing == null || !existing.otherSelected) return@edit null
            if (existing.otherText == text && current.submission is RequestUserInputSubmissionState.Editing) {
                return@edit current
            }
            return@edit current.copy(
                answers = current.answers + (questionId to existing.copy(otherText = text)),
                revision = current.nextRevision(),
                submission = RequestUserInputSubmissionState.Editing,
            )
        }
        if (hasOptions && answer !is RequestUserInputDraftAnswer.FreeForm) {
            return@edit null
        }
        val updated = RequestUserInputDraftAnswer.FreeForm(text)
        if (answer == updated && current.submission is RequestUserInputSubmissionState.Editing) {
            current
        } else {
            current.copy(
                answers = current.answers + (questionId to updated),
                revision = current.nextRevision(),
                submission = RequestUserInputSubmissionState.Editing,
            )
        }
    }

    override suspend fun submit(
        askId: AskId,
        expectedRevision: Long,
    ): Unit = ownerScope.async(
        start = CoroutineStart.UNDISPATCHED,
    ) {
        if (closed) return@async
        val captured = state.value as? RequestUserInputState.Pending
            ?: return@async
        if (
            captured.askId != askId ||
            captured.revision != expectedRevision ||
            !captured.canSubmit
        ) {
            return@async
        }
        val response = captured.arguments.toResponse(captured.answers)
        val submitting = captured.copy(
            revision = captured.nextRevision(),
            submission = RequestUserInputSubmissionState.Submitting,
        )
        if (!mutableState.compareAndSet(captured, submitting)) return@async
        try {
            ensureActive()
            dependencies.submitAnswer(askId, captured.expectedRevertClock, response)
            mutableState.compareAndSet(
                submitting,
                submitting.copy(
                    revision = submitting.nextRevision(),
                    submission = RequestUserInputSubmissionState.Accepted,
                ),
            )
        } catch (failure: CancellationException) {
            fail(
                submitting,
                "Answer submission for ask #${askId.value} was cancelled before confirmation: " +
                    failure.diagnostic(),
            )
            throw failure
        } catch (failure: Throwable) {
            fail(submitting, failure.diagnostic())
        }
    }.await()

    internal fun synchronize(update: AskUserTrackSnapshot) {
        if (closed) return
        val pending = update.pendingAsk
        val nextRevertClock = if (pending != null) update.revertClock else null
        if (pendingEntry?.askId == pending?.askId &&
            pendingEntry?.createdAt == pending?.createdAt &&
            pendingRevertClock == nextRevertClock
        ) {
            return
        }
        val previous = state.value as? RequestUserInputState.Pending
        if (previous != null) nextPendingRevision = previous.nextRevision()
        pendingEntry = pending
        pendingRevertClock = nextRevertClock
        mutableState.value = pending?.let { entry ->
            RequestUserInputState.Pending(
                askId = entry.askId,
                arguments = entry.questions,
                expectedRevertClock = update.revertClock,
                revision = nextPendingRevision,
                instanceId = nextPendingRevision,
            )
        } ?: RequestUserInputState.Idle
    }

    private fun fail(
        current: RequestUserInputState.Pending,
        message: String,
    ) {
        mutableState.compareAndSet(
            current,
            current.copy(
                revision = current.nextRevision(),
                submission = RequestUserInputSubmissionState.Failed(message),
            ),
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        observation?.cancel()
        observation = null
        pendingEntry = null
        pendingRevertClock = null
        mutableState.value = RequestUserInputState.Idle
    }

    private fun edit(
        askId: AskId,
        questionId: String,
        transform: (
            RequestUserInputState.Pending,
            RequestUserInputQuestion,
        ) -> RequestUserInputState.Pending?,
    ): Boolean {
        if (closed) return false
        while (true) {
            val current = state.value as? RequestUserInputState.Pending ?: return false
            if (
                current.askId != askId ||
                !current.canEdit
            ) {
                return false
            }
            val question = current.arguments.questions.singleOrNull { it.id == questionId }
                ?: return false
            val updated = transform(current, question) ?: return false
            if (updated === current || mutableState.compareAndSet(current, updated)) return true
        }
    }
}

private fun Throwable.diagnostic(): String =
    if (cause != null || suppressedExceptions.isNotEmpty()) stackTraceToString()
    else message?.takeIf(String::isNotBlank) ?: toString()

internal fun RequestUserInputState.Pending.nextRevision(): Long {
    check(revision < Long.MAX_VALUE) { "Request-user-input revisions are exhausted." }
    return revision + 1
}

private fun RequestUserInputArgs.toResponse(
    drafts: Map<String, RequestUserInputDraftAnswer>,
): RequestUserInputResponse = RequestUserInputResponse(
    answers = questions.associate { question ->
        val answer = requireNotNull(drafts[question.id]) {
            "Question ${question.id} has no answer draft."
        }
        question.id to when (answer) {
            is RequestUserInputDraftAnswer.Option -> RequestUserInputAnswer(listOf(answer.label))
            is RequestUserInputDraftAnswer.FreeForm -> RequestUserInputAnswer(
                answers = emptyList(),
                userNote = answer.text.trim(),
            )
            is RequestUserInputDraftAnswer.MultiSelect -> {
                val seen = HashSet<String>()
                val selected = buildList {
                    question.options.orEmpty().forEach { option ->
                        if (option.label in answer.selectedLabels && seen.add(option.label)) {
                            add(option.label)
                        }
                    }
                }
                RequestUserInputAnswer(
                    answers = selected,
                    userNote = if (answer.otherSelected) answer.otherText.trim() else null,
                )
            }
            RequestUserInputDraftAnswer.Skipped -> RequestUserInputAnswer(
                answers = emptyList(),
                skipped = true,
            )
        }
    },
)
