package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlin.concurrent.Volatile

public actual fun createScheduleDialogHandle(
    catalog: SchedulesCatalogViewModel,
    rootAgentId: AgentId,
    baseline: ScheduleItem,
    intent: ScheduleDialogIntent,
): ScheduleDialogHandle = ScheduleDialogHandleImpl(catalog, rootAgentId, baseline, intent)

private class ScheduleDialogHandleImpl(
    private val catalog: SchedulesCatalogViewModel,
    override val rootAgentId: AgentId,
    override val baseline: ScheduleItem,
    override val intent: ScheduleDialogIntent,
) : ScheduleDialogHandle {
    private val mutableState = MutableStateFlow(
        ScheduleDialogHandleState(draft = ScheduleEditDraft.from(baseline)),
    )
    override val state: StateFlow<ScheduleDialogHandleState> = mutableState.asStateFlow()

    @Volatile
    private var inFlight: Deferred<String?>? = null
    private var nextAttempt: Long = 0L

    override fun project(
        catalogState: SchedulesCatalogState,
        handleState: ScheduleDialogHandleState,
    ): ScheduleDialogState {
        val live = catalogState.containsSchedule(rootAgentId, baseline.scheduleId)
        val pending = handleState.pending
        val closed = handleState.closed
        val validationIssue: ScheduleValidationError?
        val validChangedEdit: Boolean
        when (intent) {
            ScheduleDialogIntent.Delete -> {
                validationIssue = null
                validChangedEdit = false
            }
            ScheduleDialogIntent.Edit -> when (val evaluation = evaluateEdit(handleState.draft, baseline)) {
                is EditEvaluation.Valid -> {
                    validationIssue = null
                    validChangedEdit = evaluation.changes.changed
                }
                is EditEvaluation.Invalid -> {
                    validationIssue = evaluation.error
                    validChangedEdit = false
                }
            }
        }
        val canEdit = !closed && intent == ScheduleDialogIntent.Edit && !pending
        val canDismiss = !closed && !pending
        val canSubmit = !closed && live && !pending && (intent == ScheduleDialogIntent.Delete || validChangedEdit)
        val visible = !closed && (live || pending || handleState.actionError != null)
        val shouldAutoDismiss = !closed && !live && !pending && handleState.actionError == null
        return ScheduleDialogState(
            rootAgentId = rootAgentId,
            baseline = baseline,
            intent = intent,
            draft = handleState.draft,
            live = live,
            pendingAttempt = handleState.pendingAttempt,
            validationIssue = validationIssue,
            actionError = handleState.actionError,
            closed = closed,
            canEdit = canEdit,
            canDismiss = canDismiss,
            canSubmit = canSubmit,
            visible = visible,
            shouldAutoDismiss = shouldAutoDismiss,
        )
    }

    override fun updateDraft(transform: (ScheduleEditDraft) -> ScheduleEditDraft) {
        if (intent != ScheduleDialogIntent.Edit) return
        mutableState.update { current ->
            if (current.closed || current.pending || inFlight != null) current
            else current.copy(draft = transform(current.draft))
        }
    }

    override fun submit(): Boolean {
        val current = mutableState.value
        if (current.closed || current.pending || inFlight != null) return false
        if (!catalog.state.value.containsSchedule(rootAgentId, baseline.scheduleId)) return false
        val mutation = when (intent) {
            ScheduleDialogIntent.Delete -> ScheduleMutation.Delete
            ScheduleDialogIntent.Edit -> {
                val evaluation = evaluateEdit(current.draft, baseline)
                if (evaluation !is EditEvaluation.Valid || !evaluation.changes.changed) return false
                evaluation.changes
            }
        }
        val request = catalog.submitScheduleMutation(rootAgentId, baseline.scheduleId, mutation)
        val attempt = ++nextAttempt
        inFlight = request
        mutableState.update { state ->
            state.copy(
                pendingAttempt = attempt,
                actionError = null,
            )
        }
        return true
    }

    override suspend fun awaitPending(): Boolean {
        currentCoroutineContext().ensureActive()
        val request = inFlight ?: return mutableState.value.closed
        val verb = if (intent == ScheduleDialogIntent.Delete) "delete" else "update"
        val outcome: String? = try {
            request.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                throw cancelled
            }
            "Could not confirm $verb of schedule #${baseline.scheduleId}: " +
                "request was cancelled before a receipt arrived (${describeFrontendFailure(cancelled)}). " +
                "Refresh the catalog before retrying."
        } catch (failure: Exception) {
            "Could not $verb schedule #${baseline.scheduleId}: ${describeFrontendFailure(failure)}"
        }
        if (inFlight !== request) {
            return mutableState.value.closed
        }
        inFlight = null
        if (outcome == null) {
            mutableState.update { current ->
                current.copy(
                    pendingAttempt = null,
                    actionError = null,
                    closed = true,
                )
            }
            return true
        }
        mutableState.update { current ->
            current.copy(
                pendingAttempt = null,
                actionError = outcome,
            )
        }
        return false
    }

    override fun dismiss(): Boolean {
        if (inFlight != null || mutableState.value.pending) return false
        mutableState.update { current ->
            if (current.pending || inFlight != null) current
            else if (current.closed) current
            else current.copy(closed = true)
        }
        return mutableState.value.closed
    }
}

private sealed interface EditEvaluation {
    data class Valid(val changes: ScheduleEditChanges) : EditEvaluation
    data class Invalid(val error: ScheduleValidationError) : EditEvaluation
}

private fun evaluateEdit(draft: ScheduleEditDraft, baseline: ScheduleItem): EditEvaluation =
    try {
        EditEvaluation.Valid(draft.changesFrom(baseline))
    } catch (failure: ScheduleDraftValidationException) {
        EditEvaluation.Invalid(
            ScheduleValidationError(
                field = failure.field,
                message = failure.message?.takeIf(String::isNotBlank) ?: failure.toString(),
            ),
        )
    } catch (failure: IllegalArgumentException) {
        EditEvaluation.Invalid(
            ScheduleValidationError(
                field = null,
                message = failure.message?.takeIf(String::isNotBlank) ?: failure.toString(),
            ),
        )
    }

private fun SchedulesCatalogState.containsSchedule(rootAgentId: AgentId, scheduleId: Long): Boolean =
    groups.any { environment ->
        environment.sessions.any { session ->
            session.rootAgentId == rootAgentId && session.items.any { it.scheduleId == scheduleId }
        }
    }
