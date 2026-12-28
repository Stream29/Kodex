package io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Atomic AskUser track snapshot paired with the branch [RevertClock] it was read from. */
public data class AskUserTrackSnapshot(
    public val revertClock: RevertClock,
    public val pendingAsk: AskUserEntry?,
)

/** One draft answer for a pending `ask_user` question. */
public sealed interface RequestUserInputDraftAnswer {
    /**
     * A model-provided mutually exclusive option.
     * @throws IllegalArgumentException if label is blank.
     */
    public data class Option(
        public val label: String,
    ) : RequestUserInputDraftAnswer {
        init {
            require(label.isNotBlank()) { "A request-user-input option label must not be blank." }
        }
    }

    /** A host-provided free-form answer, including the added Other choice. */
    public data class FreeForm(
        public val text: String,
    ) : RequestUserInputDraftAnswer

    /**
     * A set of model-provided options selected for a multi-select question, with an optional
     * free-form Other note.
     * @throws IllegalArgumentException if any label is blank.
     */
    public data class MultiSelect(
        public val selectedLabels: Set<String> = emptySet(),
        public val otherSelected: Boolean = false,
        public val otherText: String = "",
    ) : RequestUserInputDraftAnswer {
        init {
            require(selectedLabels.all(String::isNotBlank)) {
                "Every request-user-input option label must not be blank."
            }
        }
    }

    /** Explicitly skips this question without options or free-form text. */
    public data object Skipped : RequestUserInputDraftAnswer
}

/** Submission phase for one ask-user answer draft. */
public sealed interface RequestUserInputSubmissionState {
    /** Render editable questions and enable Submit only when every answer is valid. */
    public data object Editing : RequestUserInputSubmissionState

    /** The answer is in flight; editing and repeat submission are disabled. */
    public data object Submitting : RequestUserInputSubmissionState

    /** HTTP 200 persisted AskUserEntry received; frozen until the parallel AskUser track updates. */
    public data object Accepted : RequestUserInputSubmissionState

    /**
     * Render the message and retained draft; editing clears the failure, retry is explicit.
     * @throws IllegalArgumentException if message is blank.
     */
    public data class Failed(
        public val message: String,
    ) : RequestUserInputSubmissionState {
        init {
            require(message.isNotBlank()) {
                "A request-user-input failure message must not be blank."
            }
        }
    }
}

/** Atomic answer-draft state for one Agent, projected from the parallel AskUser track. */
public sealed interface RequestUserInputState {
    /** No unanswered AskUser entry is currently projected. */
    public data object Idle : RequestUserInputState

    /**
     * One exact unanswered `AskUserEntry` and all of its answer drafts; render options plus Other
     * and Skip, or direct text plus Skip for option-less questions. A text draft must be nonblank
     * and free of NUL (`\u0000`) to enable Submit.
     * @property instanceId Initial revision of this entry, stable across edits and submission.
     * @throws IllegalArgumentException for a negative revision, negative instance ID or unknown answer keys.
     */
    public data class Pending(
        public val askId: AskId,
        public val arguments: RequestUserInputArgs,
        public val answers: Map<String, RequestUserInputDraftAnswer> = emptyMap(),
        public val expectedRevertClock: RevertClock = RevertClock(0),
        public val revision: Long = 0,
        public val submission: RequestUserInputSubmissionState =
            RequestUserInputSubmissionState.Editing,
        public val instanceId: Long = 0,
    ) : RequestUserInputState {
        init {
            require(instanceId >= 0) { "A request-user-input instance ID must not be negative." }
            require(revision >= 0) { "A request-user-input revision must not be negative." }
            val questionIds = arguments.questions.mapTo(mutableSetOf(), RequestUserInputQuestion::id)
            require(answers.keys.all { questionId -> questionId in questionIds }) {
                "Every request-user-input answer must belong to a current question."
            }
        }

        /** False during the request and after admission while awaiting the AskUser update. */
        public val canEdit: Boolean
            get() = submission is RequestUserInputSubmissionState.Editing ||
                submission is RequestUserInputSubmissionState.Failed

        /** Whether the draft for question [index] is valid; false outside the question list. */
        public fun hasValidAnswer(index: Int): Boolean =
            arguments.questions.getOrNull(index)?.let { answers[it.id].isValidFor(it) } == true

        /** Whether every question has a valid answer and editing/submitting is available. */
        public val canSubmit: Boolean
            get() = canEdit && arguments.questions.indices.all(::hasValidAnswer)
    }
}

/**
 * Answer-draft owner for one Agent's live parallel AskUser interaction.
 *
 * Every edit includes an explicit `askId` so a delayed frontend event cannot modify a
 * replacement ask entry. Commands and pending projection are confined to the owner's
 * interaction dispatcher. Render Idle without a panel and Pending in question order;
 * keep focus, scrolling and input buffers in the renderer, not another answer authority.
 *
 * The earliest unanswered AskUser entry is projected independently of Turn activity.
 * Repeated projections of the same entry retain drafts; replacement or removal clears them.
 * Hiding a panel or switching tabs must not close this Agent-owned child.
 */
public interface RequestUserInputViewModel : AutoCloseable {
    /** Atomic draft snapshot; never a writable backend pending projection. */
    public val state: StateFlow<RequestUserInputState>

    /**
     * Selects a declared option (or toggles it for a multi-select question, starting from an empty
     * selection when replacing [RequestUserInputDraftAnswer.Skipped]) and increments revision, even
     * for a repeated selection. False for closed/stale/frozen entries, absent question or
     * undeclared label. Clears Failed on an admitted edit.
     * @throws IllegalStateException if an admitted edit exhausts the revision counter.
     * @throws IllegalArgumentException if the pending arguments declare a blank option label.
     */
    public fun selectOption(
        askId: AskId,
        questionId: String,
        label: String,
    ): Boolean

    /**
     * Activates the Other draft on a question with choices, or toggles it for a multi-select
     * question (starting from an empty selection when replacing [RequestUserInputDraftAnswer.Skipped]).
     * Text is kept on reselection or across a toggle off/on. An unchanged selection in Editing does
     * not advance revision. Clears Failed. False for closed/stale/frozen entries, absent question
     * or a question without choices (which accepts direct [updateFreeForm]).
     * @throws IllegalStateException if an admitted edit exhausts the revision counter.
     */
    public fun selectOther(
        askId: AskId,
        questionId: String,
    ): Boolean

    /**
     * Explicitly marks a question as skipped, replacing any prior options or free-form draft
     * without retaining hidden values. On a single-select question with choices, repeating Skip is
     * idempotent in Editing. On a multi-select or option-less question, clicking Skip again clears
     * the question back to unanswered. Clears Failed on an admitted edit. False for
     * closed/stale/frozen entries or an absent question.
     * @throws IllegalStateException if an admitted edit exhausts the revision counter.
     */
    public fun selectSkip(
        askId: AskId,
        questionId: String,
    ): Boolean

    /**
     * Updates raw text; with options, Other must already be selected. Returns false when the
     * current draft is [RequestUserInputDraftAnswer.Skipped] (including option-less questions), or
     * for closed/stale/frozen entries or absent/ineligible question. Unchanged text in Editing
     * returns true without advancing revision; other admitted edits clear Failed.
     * @throws IllegalStateException if an admitted change exhausts the revision counter.
     */
    public fun updateFreeForm(
        askId: AskId,
        questionId: String,
        text: String,
    ): Boolean

    /**
     * Checks [askId], revision, active submission, and completeness before freezing an answer snapshot.
     * Executes [RequestUserInputDependencies.submitAnswer] in the supplied owner scope with the
     * [RequestUserInputState.Pending.expectedRevertClock] captured from the displayed snapshot.
     * Declared options pass unchanged in `answers`. Active free-form or Other text is trimmed and
     * written to `user_note` (leaving `answers` empty when no options are selected). Skipped
     * questions emit an empty `answers` list with `skipped = true`.
     * HTTP 200 freezes the draft until the parallel AskUser track publishes the persisted answer.
     * This never waits for a Turn or for a queued Steer to settle.
     *
     * Cancelling the caller only stops awaiting owner work. Owner/dependency cancellation
     * propagates and releases Submitting: the owner closes the view model, or the still-current
     * draft becomes Failed for explicit retry. Ordinary failure also retains the current draft
     * as Failed. Late completions cannot replace a newer snapshot. There is no automatic retry.
     *
     * @throws CancellationException if the caller, owner or dependency is cancelled.
     * @throws IllegalStateException if an admitted transition exhausts revisions.
     */
    public suspend fun submit(
        askId: AskId,
        expectedRevision: Long,
    ): Unit

    /**
     * Idempotently rejects edits, publishes Idle and releases the owned observers.
     * Does not cancel accepted submissions, the owner scope, Agent or backend pending.
     */
    override fun close(): Unit
}

/**
 * Capabilities bound to one Agent; no repository, runtime or service locator is exposed.
 * Observation neither authorizes execution nor resumes the Agent.
 */
public interface RequestUserInputDependencies {
    /**
     * Initial snapshot and subsequent updates to the parallel AskUser track paired with the
     * branch [RevertClock] they were observed on, including while a Turn is idle or an ACP peer is offline.
     */
    public val askUserUpdates: Flow<AskUserTrackSnapshot>

    /**
     * Persists the answer for [askId] under write-lock CAS against [expectedRevertClock], returning the
     * persisted [AskUserEntry] without requiring an active Turn or online ACP peer.
     * @throws CancellationException if the bound wait/operation is cancelled.
     * @throws Exception if submission fails.
     */
    public suspend fun submitAnswer(
        askId: AskId,
        expectedRevertClock: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry
}

/** Whether [label] is currently selected in this draft (single- or multi-select). */
public fun RequestUserInputDraftAnswer?.isOptionSelected(label: String): Boolean = when (this) {
    is RequestUserInputDraftAnswer.Option -> this.label == label
    is RequestUserInputDraftAnswer.MultiSelect -> label in selectedLabels
    is RequestUserInputDraftAnswer.FreeForm, RequestUserInputDraftAnswer.Skipped, null -> false
}

/** Whether the free-form / Other input is active for this draft. */
public val RequestUserInputDraftAnswer?.isOtherSelected: Boolean
    get() = when (this) {
        is RequestUserInputDraftAnswer.FreeForm -> true
        is RequestUserInputDraftAnswer.MultiSelect -> otherSelected
        is RequestUserInputDraftAnswer.Option, RequestUserInputDraftAnswer.Skipped, null -> false
    }

/** Current free-form text for this draft, or empty when no free-form input is active. */
public val RequestUserInputDraftAnswer?.freeFormText: String
    get() = when (this) {
        is RequestUserInputDraftAnswer.FreeForm -> text
        is RequestUserInputDraftAnswer.MultiSelect -> if (otherSelected) otherText else ""
        is RequestUserInputDraftAnswer.Option, RequestUserInputDraftAnswer.Skipped, null -> ""
    }

private fun RequestUserInputDraftAnswer?.isValidFor(
    question: RequestUserInputQuestion,
): Boolean = when (this) {
    is RequestUserInputDraftAnswer.Option ->
        !question.isMultiSelect &&
            question.options.orEmpty().any { option -> option.label == label }

    is RequestUserInputDraftAnswer.MultiSelect -> {
        if (!question.isMultiSelect) {
            false
        } else {
            val declared = question.options.orEmpty().mapTo(mutableSetOf()) { it.label }
            val labelsValid = selectedLabels.all { it in declared }
            val otherValid = !otherSelected || otherText.isValidUserNoteDraft()
            labelsValid && otherValid && (selectedLabels.isNotEmpty() || otherSelected)
        }
    }

    is RequestUserInputDraftAnswer.FreeForm -> text.isValidUserNoteDraft()
    RequestUserInputDraftAnswer.Skipped -> true
    null -> false
}

private fun String.isValidUserNoteDraft(): Boolean =
    trim().isNotEmpty() && '\u0000' !in this
