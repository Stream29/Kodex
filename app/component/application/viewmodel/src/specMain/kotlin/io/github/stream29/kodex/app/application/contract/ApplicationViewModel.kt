package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val idleNewSessionSubmission: StateFlow<Boolean> = MutableStateFlow(false)

/** An already selected Agent under its exact tab. Selection lifetime is supplied by the page host. */
public class AgentPageActionTarget(
    public val tab: AgentTabViewModel,
    public val agent: AgentViewModel,
    private val isSelected: () -> Boolean,
) {
    public fun isCurrent(): Boolean = isSelected() && agent.lifecycle.value == AgentLifecycleState.Open
}

/**
 * Application-level ViewModel contract.
 *
 * It owns ordered Agent tabs, selection, the current exclusive popup child,
 * Session management commands, and shutdown. It does not own settings,
 * models, authentication, or Agent execution state. Implementations receive
 * a typed frontend registry, draft/catalog/Settings/Login factories
 * and directory-picker inputs; no renderer or backend resource is exposed here.
 *
 * Suspending commands serialize admission and navigation mutation. The caller
 * supplies captured child instances, not an index calculated before waiting
 * for admission. Caller cancellation cancels lock waiting or local child
 * waiting, not backend work already accepted; a cancelled/failed command is
 * not automatically retried. Failures propagate rather than becoming stale
 * target results. Earlier completed work in a batch is not rolled back.
 *
 * Each popup-opening command creates its child before changing [popup]. A
 * creation failure preserves the current popup. Success atomically replaces the
 * current open handle, then closes the replaced child. Dismissal and shutdown
 * also close popup children owned by this ViewModel. Render navigation and
 * popup independently and read mutable presentation from their exact children.
 *
 * [close] is the immediate process-disposal fallback; [shutdown] additionally
 * waits for registry cleanup. Closing local tabs does not Stop backend work,
 * delete persisted Sessions, or close the shared RPC transport.
 */
public interface ApplicationViewModel : AutoCloseable {
    /** Atomic tab order/selection; do not mirror child state into this snapshot. */
    public val navigation: StateFlow<ApplicationNavigationState>
    /** Stable reusable child, separate from persisted tabs; never recreated by navigation. */
    public val newSession: NewSessionViewModel
    /** True from application admission until the New Session command completes, even if its caller unmounts. */
    public val newSessionSubmitting: StateFlow<Boolean> get() = idleNewSessionSubmission
    /** Stable, lazy grouped catalog; independent of selected Agents and exclusive popups. */
    public val sessionCatalog: SessionGroupsViewModel? get() = null
    public val tasksCatalog: TasksCatalogViewModel? get() = null
    /** Lazily owned global schedules catalog when the host supplies a schedules port. */
    public val schedulesCatalog: SchedulesCatalogViewModel? get() = null
    public val subagentsSidebar: SubagentsSidebarViewModel? get() = null
    /** Stable application children, available when the host supplies a workspace-files port. */
    public val workspaceFiles: WorkspaceFilesViewModel? get() = null
    public val workspacePreview: WorkspacePreviewViewModel? get() = null
    /** Live control rejection notices. The host may supply its existing notification host. */
    public val toastHost: FrontendToastHost? get() = null
    /** The exclusive overlay; children are borrowed by its renderer. */
    public val popup: StateFlow<ApplicationPopupState>

    /**
     * Opens or reuses one Session child and selects its tab without mutating Session lifecycle.
     * @throws IllegalStateException if the Application is closed or the registry
     * violates stable-handle reuse.
     * @throws Exception if opening fails; navigation remains unchanged.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     */
    public suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel

    /** Opens or reuses an exact Agent without mutating persisted state. */
    public suspend fun openAgent(agentId: AgentId): AgentTabViewModel

    /**
     * Restores tab order only while [expected] is still the initial navigation snapshot.
     * Returns after publishing the handles, without waiting for the foreground open or the
     * background metadata batch. A null [selected] keeps the New Session page selected.
     */
    public suspend fun restoreTabs(
        expected: ApplicationNavigationState,
        agentIds: List<AgentId>,
        selected: AgentId?,
    ): Unit

    /** Validates the exact creation row both before and after opening its child. */
    public suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
    ): Unit

    /** Validates the exact creation row (including optional ordinal) both before and after opening its child. */
    public suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
        ordinal: Int?,
    ): Unit = enterChild(source, index, generation, revision, childAgentId)

    /** Validates a main-history subagent row (created or completed) both before and after opening its child. */
    public suspend fun enterChildFromHistory(
        source: AgentPageActionTarget,
        generation: Long,
        rowKey: HistoryRowKey,
        childAgentId: AgentId,
    ): Unit = Unit

    /** Selects the direct parent without closing the child, then attempts the requested anchor. */
    public suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor): Unit

    /** Selects the immediate parent without moving its history viewport. */
    public suspend fun returnToParent(source: AgentPageActionTarget): Unit =
        returnToParent(source, AgentParentAnchor.Creation)

    /**
     * Selects the captured [target] at its current position after acquiring admission.
     *
     * Membership is referential (`===`), not name/index/value equality. A moved
     * but still-owned child is selected in its current slot. Returns false if
     * the instance has been removed; does not select its replacement.
     * No child is closed and no backend command is issued.
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws kotlinx.coroutines.CancellationException if cancelled while waiting
     * for admission; no selection is made by that waiting call.
     */
    public suspend fun selectTab(target: AgentTabViewModel): Boolean

    /**
     * Selects the existing singleton without creating a backend Session or a child.
     * @throws IllegalStateException if closed.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openNewSession(environmentId: String? = null, cwd: String? = null): Unit

    /**
     * Closes one child handle without deleting persisted Session data.
     *
     * A popup owned by [target], including Login's retained Settings or an
     * Agent-bound directory popup, is closed in the same serialized command.
     * Returns false when [target] was already absent. Closing the last tab
     * selects the existing New Session child. A surviving selected instance stays
     * selected; removing a background tab while on New Session does not switch pages.
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if local release fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * navigation already updated before a release wait is not rolled back.
     */
    public suspend fun closeTab(target: AgentTabViewModel): Boolean

    /** Archives an exact owned root Session; closes its tab only when [closeTab] is true and archiving succeeds. */
    public suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean = false): Boolean

    /** Unarchives an exact owned root Session. */
    public suspend fun unarchiveSession(target: AgentTabViewModel): Boolean

    /** Completes an exact owned subagent without closing its tab. */
    public suspend fun completeAgent(target: AgentTabViewModel, outcome: AgentCompletionOutcome): Boolean

    /** Reopens an exact owned subagent. Neither success nor failure releases the current binding. */
    public suspend fun reopenAgent(target: AgentTabViewModel): Boolean

    /**
     * Selects the created tab and observes its errors before submitting the first turn.
     * Blank, stale and in-progress duplicate events return null without effects.
     * Admission rejects duplicates before waiting for the application command mutex;
     * revision is checked again at the mutation boundary.
     *
     * Creation, 202 submit admission, reset and navigation belong to
     * the surviving frontend command owner, not the renderer's waiting coroutine.
     * Acceptance is not a successful Turn; execution failures arrive via the live error feed.
     * Cancelling that wait does not cancel accepted work. A live waiter receives the
     * original failure; an abandoned wait routes failures through the owner's existing
     * CoroutineExceptionHandler (the host's reportUnhandledError outlet), never both.
     * A failed or unknown admission preserves the opened tab and draft for explicit retry.
     * A late receipt never changes selection; closing the tab detaches it and returns null
     * if admission completes after removal.
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if creation, storage, opening, or
     * transport fails; the actual failure escapes without catch-all conversion.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * backend work already accepted is not cancelled or automatically retried.
     */
    public suspend fun submitNewSession(expectedRevision: Long): ApplicationTab?

    /**
     * Opens Settings for the exact currently-owned [target], or no Session for null.
     * @throws IllegalArgumentException if target is no longer owned.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openSettingsPopup(
        target: AgentTabViewModel?,
        initialPage: SettingsPage,
    ): ApplicationPopupState.Settings

    /** Opens settings for the bound Agent; returns null if its page is no longer selected. */
    public suspend fun openAgentSettingsPopup(target: AgentPageActionTarget): ApplicationPopupState.Settings? = null

    /** Opens a working-directory picker whose eventual selection still requires the captured Agent page. */
    public suspend fun openAgentWorkingDirectoryPopup(target: AgentPageActionTarget): ApplicationPopupState.WorkingDirectory? = null

    /** Seeds an unset Files root from the selected Agent's confirmed cwd when Files is shown. */
    public fun initializeWorkspaceFiles(): Unit = Unit

    /**
     * Opens the shared picker for Files. Confirmation changes only the Files root, and remains
     * valid through tab changes while this exact popup stays open. Returns null without the port.
     *
     * @throws IllegalStateException if the application owner is closed.
     * @throws Exception if picker creation fails; the prior popup is preserved.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openWorkspaceFilesDirectoryPopup(): ApplicationPopupState.WorkingDirectory? = null

    /**
     * Opens a Rename child for the exact currently-owned [target].
     * @throws IllegalArgumentException if target is no longer owned.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openRenameSessionPopup(
        target: AgentTabViewModel,
    ): ApplicationPopupState.RenameSession

    /** True unless an open tab in this root's subtree holds an active Turn. */
    public fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean

    /**
     * Opens a Delete child for the captured persisted index, even without an open root tab.
     * Returns null if an open tab in the subtree holds an active Turn.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openDeleteSessionPopup(
        rootAgentId: AgentId,
    ): ApplicationPopupState.DeleteSession?

    /** Opens Delete only for the captured root tab, not for a same-index replacement. */
    public suspend fun openDeleteSessionPopup(target: AgentTabViewModel): ApplicationPopupState.DeleteSession?

    /**
     * Opens independently disposable Login, retaining the exact Settings [returnTo].
     * Dismissal restores that same Settings child; target closure closes both.
     * @throws IllegalStateException if closed or returnTo is not the current popup.
     * @throws Exception if Login creation fails, preserving Settings.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openLoginPopup(
        returnTo: ApplicationPopupState.Settings,
        target: io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget =
            io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget.CreateNew(),
    ): ApplicationPopupState.Login

    /**
     * Opens a directory picker for the singleton, an owned Session or exact Agent.
     * @throws IllegalArgumentException if target is no longer owned/current.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openWorkingDirectoryPopup(
        target: ExecutionSettingsEditor,
    ): ApplicationPopupState.WorkingDirectory

    /**
     * Dismisses/closes [expected] only while it is the current exact open instance.
     * Returns false after replacement, dismissal, or owner close. Login dismissal
     * closes only Login and restores its retained Settings. This synchronous
     * operation does not launch work or depend on the caller's coroutine lifetime.
     */
    public fun dismissPopup(expected: ApplicationPopupState.Open): Boolean

    /**
     * Stops new commands, cancels/joins accepted local commands, closes the singleton,
     * popup and tab children, and waits for registry cleanup. Repeated calls are
     * idempotent. The host must
     * invoke this in its cleanup scope even after renderer/caller cancellation.
     * Does not Stop accepted backend work or release the host Home/transport.
     *
     * @throws Exception if child/registry cleanup fails; the host preserves its
     * primary failure and records cleanup failure as suppressed where applicable.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled
     * while awaiting admission/cleanup; [close] remains the immediate fallback.
     */
    public suspend fun shutdown(): Unit

    /** Immediate idempotent local close fallback; suspending cleanup uses [shutdown]. */
    override fun close(): Unit
}
