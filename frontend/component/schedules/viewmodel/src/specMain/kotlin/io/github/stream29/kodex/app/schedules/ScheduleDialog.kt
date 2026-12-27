package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.StateFlow

/** Operation fixed when a schedule dialog instance opens. */
public enum class ScheduleDialogIntent {
    Edit,
    Delete,
}

/**
 * Per-instance mutable state owned by a [ScheduleDialogHandle].
 * Stored on the handle rather than transient UI composition memory so overlay remounts
 * preserve draft edits, the active attempt token, and the instance's own failure diagnostic.
 */
public data class ScheduleDialogHandleState(
    public val draft: ScheduleEditDraft,
    public val pendingAttempt: Long? = null,
    public val actionError: String? = null,
    public val closed: Boolean = false,
) {
    public val pending: Boolean get() = pendingAttempt != null
}

/**
 * Pure UI and command-admission projection computed from [ScheduleDialogHandleState]
 * and the current [SchedulesCatalogState] snapshot.
 */
public data class ScheduleDialogState(
    public val rootAgentId: AgentId,
    public val baseline: ScheduleItem,
    public val intent: ScheduleDialogIntent,
    public val draft: ScheduleEditDraft,
    public val live: Boolean,
    public val pendingAttempt: Long?,
    public val validationIssue: ScheduleValidationError?,
    public val actionError: String?,
    public val closed: Boolean,
    public val canEdit: Boolean,
    public val canDismiss: Boolean,
    public val canSubmit: Boolean,
    public val visible: Boolean,
    public val shouldAutoDismiss: Boolean,
) {
    public val pending: Boolean get() = pendingAttempt != null
    public val validationError: String? get() = validationIssue?.message
}

/**
 * Single-instance schedule edit/delete dialog controller shared by Web and TUI.
 *
 * Creating or using a handle never subscribes to [SchedulesCatalogViewModel.state].
 * All command methods re-validate authority synchronously against the handle's latest state
 * and live catalog snapshot without relying on captured UI closures.
 */
public interface ScheduleDialogHandle {
    public val rootAgentId: AgentId
    public val baseline: ScheduleItem
    public val intent: ScheduleDialogIntent
    public val state: StateFlow<ScheduleDialogHandleState>

    /** Projects UI visibility, validation, and action enablement against [catalogState]. */
    public fun project(
        catalogState: SchedulesCatalogState,
        handleState: ScheduleDialogHandleState = state.value,
    ): ScheduleDialogState

    /**
     * Atomically updates the draft from the handle's latest draft when
     * `intent == Edit && !closed && !pending`; ignored otherwise.
     */
    public fun updateDraft(transform: (ScheduleEditDraft) -> ScheduleEditDraft)

    /**
     * Shared entrypoint for button click and Enter submission.
     * Re-checks `!closed`, no in-flight request, live target presence in the catalog's current
     * snapshot, and (for [ScheduleDialogIntent.Edit]) a valid non-empty delta against [baseline].
     * When admitted, clears this handle's `actionError`, dispatches via
     * [SchedulesCatalogViewModel.submitScheduleMutation], and records a monotonically increasing
     * `pendingAttempt`.
     */
    public fun submit(): Boolean

    /**
     * Awaits the currently in-flight catalog receipt for this handle.
     *
     * - If the calling coroutine is cancelled while awaiting, the in-flight request is neither
     *   cleared nor cancelled so a remounted observer can continue awaiting the original receipt
     *   without re-submitting.
     * - On normal completion of the current receipt: clears pending state; `null` marks `closed`
     *   and returns `true`; a non-null diagnostic records `actionError`, keeps `draft`, and
     *   returns `false`.
     * - If the observer remains active while the underlying catalog request itself is cancelled
     *   externally, clears pending state, records an unknown-outcome diagnostic, and returns
     *   `false` without claiming success or auto-retrying.
     */
    public suspend fun awaitPending(): Boolean

    /**
     * Rejects dismissal (`false`) while a request is in flight; otherwise idempotently marks
     * the handle `closed = true` and returns `true`.
     */
    public fun dismiss(): Boolean
}

public expect fun createScheduleDialogHandle(
    catalog: SchedulesCatalogViewModel,
    rootAgentId: AgentId,
    baseline: ScheduleItem,
    intent: ScheduleDialogIntent,
): ScheduleDialogHandle
