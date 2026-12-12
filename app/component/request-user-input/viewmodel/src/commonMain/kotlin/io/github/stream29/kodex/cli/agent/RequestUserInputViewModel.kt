package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDependencies
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDraftAnswer
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputSubmissionState
import io.github.stream29.kodex.app.agent.contract.RequestUserInputViewModel
import io.github.stream29.kodex.rpc.models.TurnControlRequests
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
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual fun createRequestUserInputViewModel(
    dependencies: RequestUserInputDependencies,
    ownerScope: CoroutineScope,
): RequestUserInputViewModel = RequestUserInputViewModelImpl(
    dependencies,
    ownerScope,
).also { view ->
    view.observation = ownerScope.launch {
        try {
            launch(start = CoroutineStart.UNDISPATCHED) {
                dependencies.turnErrors.collect(view::reject)
            }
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

    override fun updateFreeForm(
        askId: AskId,
        questionId: String,
        text: String,
    ): Boolean = edit(askId, questionId) { current, question ->
        val answer = current.answers[questionId]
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

    @OptIn(ExperimentalUuidApi::class)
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
        val commandId = (captured.submission as? RequestUserInputSubmissionState.Failed)?.retryCommandId
            ?: Uuid.generateV7().toString()
        val submitting = captured.copy(
            revision = captured.nextRevision(),
            submission = RequestUserInputSubmissionState.Submitting(commandId),
        )
        if (!mutableState.compareAndSet(captured, submitting)) return@async
        try {
            ensureActive()
            val receipt = dependencies.submitAnswer(askId, TurnControlRequests.SubmitAskUserAnswer(commandId, response))
            check(receipt.commandId == commandId) {
                "Answer receipt for ask #${askId.value} has command ID ${receipt.commandId}; expected $commandId."
            }
            mutableState.compareAndSet(
                submitting,
                submitting.copy(
                    revision = submitting.nextRevision(),
                    submission = RequestUserInputSubmissionState.Accepted(receipt.commandId),
                ),
            )
        } catch (failure: CancellationException) {
            // Awaiter cancellation does not reach this owner operation. If the operation
            // itself is cancelled, admission is unknown; an unchanged retry keeps its ID.
            fail(
                submitting,
                "Answer submission for ask #${askId.value} (command $commandId) was cancelled before admission was confirmed: " +
                    failure.diagnostic(),
                retryCommandId = commandId,
            )
            throw failure
        } catch (failure: Throwable) {
            fail(submitting, failure.diagnostic(), retryCommandId = commandId)
        }
    }.await()

    internal fun synchronize(snapshot: AskUserSnapshot?) {
        if (closed) return
        val pending = snapshot?.entries?.asSequence()?.filter(AskUserEntry::isPending)?.minByOrNull(AskUserEntry::askId)
        if (pendingEntry?.askId == pending?.askId && pendingEntry?.createdAt == pending?.createdAt) return
        val previous = state.value as? RequestUserInputState.Pending
        if (previous != null) nextPendingRevision = previous.nextRevision()
        pendingEntry = pending
        mutableState.value = pending?.let { entry ->
            RequestUserInputState.Pending(
                askId = entry.askId,
                arguments = entry.questions,
                revision = nextPendingRevision,
            )
        } ?: RequestUserInputState.Idle
    }

    internal fun reject(error: TurnError) {
        val current = state.value as? RequestUserInputState.Pending ?: return
        val commandId = when (val phase = current.submission) {
            is RequestUserInputSubmissionState.Submitting -> phase.commandId
            is RequestUserInputSubmissionState.Accepted -> phase.commandId
            is RequestUserInputSubmissionState.Failed -> phase.retryCommandId
            RequestUserInputSubmissionState.Editing -> null
        }
        if (commandId == error.commandId) {
            fail(current, "Ask #${current.askId.value}, command ${error.commandId} (${error.kind}, ${error.code}): ${error.message}")
        }
    }

    private fun fail(
        current: RequestUserInputState.Pending,
        message: String,
        retryCommandId: String? = null,
    ) {
        mutableState.compareAndSet(
            current,
            current.copy(
                revision = current.nextRevision(),
                submission = RequestUserInputSubmissionState.Failed(message, retryCommandId),
            ),
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        observation?.cancel()
        observation = null
        pendingEntry = null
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
        question.id to RequestUserInputAnswer(
            answers = when (answer) {
                is RequestUserInputDraftAnswer.Option -> listOf(answer.label)
                is RequestUserInputDraftAnswer.FreeForm -> listOf("user_note: ${answer.text.trim()}")
                is RequestUserInputDraftAnswer.MultiSelect -> buildList {
                    question.options.orEmpty().forEach { option ->
                        if (option.label in answer.selectedLabels) {
                            add(option.label)
                        }
                    }
                    if (answer.otherSelected) {
                        add("user_note: ${answer.otherText.trim()}")
                    }
                }
            },
        )
    },
)
