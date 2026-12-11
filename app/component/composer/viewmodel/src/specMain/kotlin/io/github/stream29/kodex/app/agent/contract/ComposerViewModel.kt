package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Exact Agent or New Session address bound to one Composer child. */
@kotlin.jvm.JvmInline
public value class ComposerOwnerId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "A Composer owner identity must not be blank." }
    }
}

/** The business operation whose failure is being presented or reported. */
public enum class ComposerOperation {
    Submit,
    Steer,
}

/** A framework-free failure summary retained by the component. */
public data class ComposerFailure(
    public val operation: ComposerOperation,
    public val message: String,
    /** A rejection received on the live stream, not a transport failure. */
    public val turnError: TurnError? = null,
    /** Original exception from submission or receipt validation, when applicable. */
    public val cause: Throwable? = null,
) {
    init {
        require(message.isNotBlank()) { "A Composer failure message must not be blank." }
    }
}

/** What the owner has observed in the authoritative control queue, not an execution result. */
public enum class ComposerQueueStatus {
    Unobserved,
    Queued,
    OutcomeUnknown,
}

/** Submission feedback for the latest attempt; the renderer owns no copy of this state. */
public sealed interface ComposerSubmissionState {
    /** The draft can be edited and an explicit command may be admitted. */
    public data object Editing : ComposerSubmissionState

    /** A command is awaiting its HTTP admission receipt. */
    public data class Submitting(
        public val commandId: String,
        public val queue: ComposerQueueStatus = ComposerQueueStatus.Unobserved,
    ) : ComposerSubmissionState

    /** The command was accepted for processing, not confirmed to have executed. */
    public data class Accepted(
        public val commandId: String,
        public val queue: ComposerQueueStatus,
    ) : ComposerSubmissionState

    /**
     * Admission failed or the live stream reported a rejection. An admission failure retains the
     * draft; a rejection after admission never overwrites the current editor contents.
     */
    public data class Failed(
        public val failure: ComposerFailure,
    ) : ComposerSubmissionState
}

/** The only request-user-input information a Composer may project. */
public sealed interface ComposerRequestInputPresentation {
    /** No sibling request-user-input interaction is currently presented. */
    public data object None : ComposerRequestInputPresentation

    /**
     * A sibling child owns the pending answers and lifecycle.
     *
     * [title] and [questionCount] are presentation facts only. The Composer does
     * not expose, copy or mutate answer drafts.
     *
     * @throws IllegalArgumentException if [title] is blank or [questionCount] is negative.
     */
    public data class Pending(
        public val title: String,
        public val questionCount: Int,
    ) : ComposerRequestInputPresentation {
        init {
            require(title.isNotBlank()) { "A request-user-input title must not be blank." }
            require(questionCount >= 0) {
                "A request-user-input question count must not be negative."
            }
        }
    }
}

/** Renderer branch derived from business state and sibling presentation. */
public enum class ComposerMode {
    Empty,
    Ready,
    Running,
    Steer,
    RequestInput,
    Error,
    Closed,
}

/** Lifecycle of the component, independent from the backend Agent lifecycle. */
public enum class ComposerLifecycle {
    Open,
    Closed,
}

/**
 * Complete framework-free Composer projection.
 *
 * [text], [cursorOffset] and [revision] are the component's editable projection. Selection,
 * focus, widget buffer, scroll viewport and layout remain renderer-local.
 * [pendingSteer] is derived from the backend's [ControlsSnapshot], never from optimistic submissions.
 *
 * @throws IllegalArgumentException if [revision] is negative or [ownerId] is invalid.
 */
public data class ComposerState(
    public val ownerId: ComposerOwnerId,
    public val text: String = "",
    public val revision: Long = 0,
    /** The current insertion point retained for hosts that restore the editable projection. */
    public val cursorOffset: Int = text.length,
    public val running: Boolean = false,
    public val pendingSteer: List<AgentCommit.Steerable> = emptyList(),
    public val requestInput: ComposerRequestInputPresentation =
        ComposerRequestInputPresentation.None,
    public val submission: ComposerSubmissionState = ComposerSubmissionState.Editing,
    public val lifecycle: ComposerLifecycle = ComposerLifecycle.Open,
    /** Transport freshness gates submission, not local editing. */
    public val submitEnabled: Boolean = true,
) {
    init {
        require(revision >= 0) { "A Composer revision must not be negative." }
        require(cursorOffset in 0..text.length) {
            "Composer cursor offset must be within the draft."
        }
    }

    /** Selects the renderer branch without introducing renderer state into the component. */
    public val mode: ComposerMode
        get() = when {
            lifecycle == ComposerLifecycle.Closed -> ComposerMode.Closed
            submission is ComposerSubmissionState.Failed -> ComposerMode.Error
            requestInput is ComposerRequestInputPresentation.Pending ->
                ComposerMode.RequestInput
            pendingSteer.isNotEmpty() -> ComposerMode.Steer
            running -> ComposerMode.Running
            text.isBlank() -> ComposerMode.Empty
            else -> ComposerMode.Ready
        }
}

/**
 * Unified port for submitting user input to the exact Agent or New Session owner.
 *
 * Bind [ownerId] to the exact owner and preserve the request's `commandId` through transport
 * retries and the 202 receipt. The adapter may supply its owner-specific epoch/invocation fence.
 *
 * @throws CancellationException when the caller or owner cancels the operation.
 * @throws Exception when submission fails; the component reports the failure without claiming
 * that no persistence occurred.
 */
public fun interface ComposerSubmitPort {
    public suspend fun submit(
        ownerId: ComposerOwnerId,
        request: TurnControlRequests.Submit,
    ): TurnControlAccepted
}

/** Owner-scoped backend observations; no command authority is exposed. */
public interface ComposerRuntimePort {
    public val running: StateFlow<Boolean>
    public val controlsSnapshot: StateFlow<ControlsSnapshot>
    /** Live, non-replaying errors for this exact agent. The adapter owns reconnection. */
    public val turnErrors: Flow<TurnError>
    public val submitEnabled: StateFlow<Boolean>? get() = null
}

/**
 * Presentation-only sibling port for request-user-input.
 *
 * It must be adapted from the sibling child; exposing this port does not authorize completion,
 * answer editing, resume, or lifecycle changes.
 */
public interface ComposerRequestInputPort {
    public val presentation: StateFlow<ComposerRequestInputPresentation>
}

/**
 * Typed failure sink for the exact owner operation.
 *
 * @throws Exception if the host cannot record the failure.
 */
public fun interface ComposerFailureReporter {
    public fun report(
        ownerId: ComposerOwnerId,
        failure: ComposerFailure,
    ): Unit
}

/** Narrow, fully typed dependencies required by one Composer child. */
public interface ComposerDependencies {
    public val runtime: ComposerRuntimePort
    public val submit: ComposerSubmitPort
    public val requestInput: ComposerRequestInputPort
    public val failures: ComposerFailureReporter
}

/**
 * Owns one fixed owner's draft, exact revision admission and command ordering.
 *
 * The renderer may keep a widget buffer and cursor, but it must send accepted text here and read
 * [state] directly. [update] advances revision only for admitted text/cursor edits;
 * [submit] captures the owner and revision, trims only the command payload, chooses submit versus
 * steer failure wording from the fixed runtime's current value, and clears only after a matching
 * 202 receipt. The queue projection and live errors do not establish any durable success.
 */
public interface ComposerViewModel : AutoCloseable {
    /** Atomic component state; no Mosaic or terminal type is exposed. */
    public val state: StateFlow<ComposerState>

    /**
     * Replaces text and cursor and returns its exact resulting revision.
     *
     * An unchanged text/cursor pair retains its revision unless clearing a failed submission.
     * Edits are ignored while an admitted command is submitting. The default cursor is the end
     * of the supplied text; widget edits pass their actual cursor explicitly.
     *
     * @throws IllegalArgumentException if [cursorOffset] is outside [text].
     * @throws IllegalStateException if the child is closed or revisions are exhausted.
     */
    public fun update(text: String, cursorOffset: Int = text.length): Long

    /**
     * Clears exactly [expectedRevision], normally after an owner adapter has consumed it.
     * Returns false for stale, submitting or closed state; an already-empty exact
     * draft is a successful no-op and does not advance revision.
     *
     * @throws IllegalStateException if an admitted clear would exhaust revisions.
     */
    public fun clear(expectedRevision: Long): Boolean

    /**
     * Sends one exact draft through [ComposerSubmitPort] and clears it after a matching 202 receipt.
     * Stale, empty, submitting, or closed drafts are ignored without side effects.
     *
     * The component never retries, compensates or rolls back accepted work. Caller and dependency
     * cancellation propagate as [CancellationException]. Non-cancellation failures retain the draft
     * as [ComposerSubmissionState.Failed] when the captured owner/revision is still current.
     * Late success/failure after close cannot publish local state; successful work still uses
     * its captured exact owner port.
     *
     * @throws CancellationException for caller, owner or dependency cancellation.
     * @throws IllegalStateException if an admitted transition exhausts revisions.
     * @throws IllegalArgumentException if a dependency failure cannot be represented with a
     * nonblank message.
     * @throws Exception if the dependency's failure reporter itself fails.
     */
    public suspend fun submit(expectedRevision: Long): Unit

    /**
     * Closes observations and rejects future local commands. It does not cancel already accepted
     * submit/steer work, the borrowed owner scope, the Agent, or sibling request-user-input child.
     * Late callbacks are stale and cannot publish into this closed state.
     */
    override fun close(): Unit
}
