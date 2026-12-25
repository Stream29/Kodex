package io.github.stream29.kodex.frontend.component.composer.viewmodel.contract

import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.flow.StateFlow

/** Exact address bound to one Composer child. */
@kotlin.jvm.JvmInline
public value class ComposerOwnerId(public val value: String) {
    init {
        require(value.isNotBlank()) { "A Composer owner identity must not be blank." }
    }
}

/** A failed admission, with the original diagnostic retained for the host. */
public data class ComposerFailure(public val message: String, public val cause: Throwable? = null) {
    init {
        require(message.isNotBlank()) { "A Composer failure message must not be blank." }
    }
}

/** Submission feedback for the latest attempt; a 202 returns directly to editing. */
public sealed interface ComposerSubmissionState {
    public data object Editing : ComposerSubmissionState
    public data class Submitting(public val commandId: String) : ComposerSubmissionState
    public data class Failed(public val failure: ComposerFailure) : ComposerSubmissionState
}

/** Lifecycle of the component, independent from the backend Agent lifecycle. */
public enum class ComposerLifecycle {
    Open,
    Closed,
}

/** Revisioned draft projection. Selection, focus, widget buffer and layout remain renderer-local. */
public data class ComposerState(
    public val ownerId: ComposerOwnerId,
    public val text: String = "",
    public val revision: Long = 0,
    public val cursorOffset: Int = text.length,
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
}

/** Preserves the exact owner and command ID through transport retries and the 202 receipt. */
public fun interface ComposerSubmitPort {
    public suspend fun submit(ownerId: ComposerOwnerId, request: TurnControlRequests.Submit): TurnControlAccepted
}

public fun interface ComposerFailureReporter {
    public fun report(ownerId: ComposerOwnerId, failure: ComposerFailure): Unit
}

/** Admission dependencies for an active Agent; a New Session draft is submitted by its owner. */
public interface ComposerDependencies {
    public val submitEnabled: StateFlow<Boolean>? get() = null
    public val submit: ComposerSubmitPort
    public val failures: ComposerFailureReporter
}

/** Owns one fixed owner's draft and exact revision admission. */
public interface ComposerViewModel : AutoCloseable {
    public val state: StateFlow<ComposerState>

    /**
     * Replaces text and cursor and returns the exact resulting revision.
     * An unchanged edit is a no-op unless it dismisses a failure. Edits are ignored while submitting.
     */
    public fun update(text: String, cursorOffset: Int = text.length): Long

    /** Clears the exact revision unless closed or submitting; an already-empty draft is a no-op. */
    public fun clear(expectedRevision: Long): Boolean

    /**
     * Admits a nonblank active-Agent draft in the owner scope and clears it after a matching 202.
     * A stale, disabled, draft-only, submitting or closed Composer does not send a command.
     * Caller cancellation only stops waiting; owner or dependency cancellation ends the attempt.
     * A direct admission failure retains the draft. Live TurnErrors belong to the Application.
     */
    public suspend fun submit(expectedRevision: Long): Unit

    /** Stops observations and local publication, without cancelling the borrowed owner scope. */
    override fun close(): Unit
}
