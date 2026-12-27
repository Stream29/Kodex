package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import kotlinx.coroutines.flow.StateFlow

public enum class SessionOpenResult { Selected, Superseded, Recheck }

/** One delayed selection intent, bound to the original Application and root. */
public interface SessionOpenHandle {
    /**
     * Checks [valid] synchronously under the navigation lock before and after local acquisition.
     * Selected (including reselection) and Superseded are final. Recheck means no selection was
     * committed; only fresh evidence for the same intent can justify another attempt.
     */
    public suspend fun tryOpen(valid: () -> Boolean): SessionOpenResult
}

public sealed interface WorkingDirectoryTarget {
    public data object NewSession : WorkingDirectoryTarget
    public data object EnvironmentFiles : WorkingDirectoryTarget
}

public sealed interface ChildNavigationOrigin {
    public class HistoryIndex(
        public val generation: Long, public val revision: Long, public val index: Long, public val partIndex: Int?,
    ) : ChildNavigationOrigin
    public class MainHistory(public val generation: Long, public val rowKey: HistoryRowKey) : ChildNavigationOrigin
}

/** An already selected Agent under its exact tab. Selection lifetime is supplied by the page host. */
public class AgentPageActionTarget(
    public val tab: AgentTabViewModel,
    public val agent: AgentViewModel,
    private val isSelected: () -> Boolean,
) : WorkingDirectoryTarget {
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
    public fun subscribeSummaries(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable
    public val summaries: StateFlow<Map<AgentId, AgentSummary>>
    /** Atomic tab order/selection; do not mirror child state into this snapshot. */
    public val navigation: StateFlow<ApplicationNavigationState>
    /** Stable reusable child, separate from persisted tabs; never recreated by navigation. */
    public val newSession: NewSessionViewModel
    /** Stable, lazy grouped catalog; independent of selected Agents and exclusive popups. */
    public val sessionCatalog: SessionGroupsViewModel? get() = null
    public val tasksCatalog: TasksCatalogViewModel? get() = null
    /** Lazily owned global schedules catalog when the host supplies a schedules port. */
    public val schedulesCatalog: SchedulesCatalogViewModel? get() = null
    public val subagentsSidebar: SubagentsSidebarViewModel? get() = null
    /** Stable application children, available when the host supplies a environment-files port. */
    public val environmentFiles: EnvironmentFilesViewModel? get() = null
    public val environmentPreview: EnvironmentPreviewViewModel? get() = null
    /** Read-only environment file reader, available when the host supplies an environment-files port. */
    public val environmentFileReader: EnvironmentFileReader? get() = null
    /** Bounded per-environment registry of recently confirmed canonical directories. */
    public val recentDirectories: RecentDirectoriesRegistry? get() = null
    /** Live control rejection notices. The host may supply its existing notification host. */
    public val toastHost: FrontendToastHost? get() = null
    /** The exclusive overlay; children are borrowed by its renderer. */
    public val popup: StateFlow<ApplicationPopupState>

    /**
     * Opens or reuses one Session tab and selects it immediately without waiting for remote binding
     * readiness or mutating Session lifecycle. Activation and binding proceed asynchronously on the tab.
     * @throws IllegalStateException if the Application is closed or the registry
     * violates stable-handle reuse.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled before admission.
     */
    public suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel

    /** Replaces the previous intent without opening a tab. Explicit selection supersedes it; restoration does not. */
    public suspend fun beginSessionOpen(rootAgentId: AgentId): SessionOpenHandle

    /**
     * Restores tab order only while [expected] is still the initial navigation snapshot and
     * [openNewSession] has not committed an explicit selection. Otherwise returns normally
     * without acquiring handles or publishing navigation. Restoration does not wait for the
     * foreground open or background metadata batch. A null [selected] keeps New Session selected.
     */
    public suspend fun restoreTabs(
        expected: ApplicationNavigationState,
        agentIds: List<AgentId>,
        selected: AgentId?,
    ): Unit

    /** Validates the selected binding and exact history row under admission, then selects the child tab immediately. */
    public suspend fun enterChild(source: AgentPageActionTarget, childAgentId: AgentId, origin: ChildNavigationOrigin): Unit
    /**
     * Selects the parent tab immediately under admission.
     *
     * @param anchor `null` only selects the parent tab; non-null requests exact locating for that
     * child event once the parent binding is ready while still selected.
     * @throws IllegalStateException if the Application is closed or the registry violates
     * stable-handle reuse at admission.
     * @throws kotlinx.coroutines.CancellationException if cancellation is observed during
     * admission, while waiting for the parent binding, or before locating is requested.
     */
    public suspend fun returnToParent(source: AgentPageActionTarget, anchor: ChildKind? = null): Unit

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
     * Committing this choice ends initial tab restoration eligibility for this instance,
     * even when New Session was already selected.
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

    /**
     * Closes every open child handle other than the captured [target] without
     * stopping backend work or deleting persisted Session data.
     *
     * Membership of [target] is checked referentially (`===`) against live
     * [navigation] after acquiring command admission. Returns false without
     * mutating navigation when [target] is absent or no other tabs are open.
     * Popups owned by any removed tab, including Login's retained Settings or
     * an Agent-bound directory popup, are closed in the same serialized command;
     * global popups without a removed tab owner remain open. If the selected tab
     * is removed, selection falls back to [target]; staying on New Session keeps
     * New Session selected. Every removed handle is shut down even if an earlier
     * release throws, attaching subsequent failures via [Throwable.addSuppressed].
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if local release fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * navigation already updated before a release wait is not rolled back.
     */
    public suspend fun closeOtherTabs(target: AgentTabViewModel): Boolean

    /**
     * Closes every live tab whose summary identifies a completed Agent Tab,
     * including the menu's clicked tab when it also matches, without stopping
     * backend work or deleting persisted Session data.
     *
     * Matching tabs are evaluated against live [navigation] and [summaries] after
     * acquiring command admission; no menu-time target list is reused. Returns
     * false without mutating navigation when no tab matches. Popups owned by any
     * removed tab, including Login's retained Settings or an Agent-bound directory
     * popup, are closed in the same serialized command; global popups and popups
     * owned by surviving tabs remain open. A surviving selected tab stays selected;
     * if the selected tab is removed, selection follows the existing `afterRemoval`
     * fallback and returns to New Session when every tab is removed. Every removed
     * handle is shut down even if an earlier release throws, attaching subsequent
     * failures via [Throwable.addSuppressed].
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if local release fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * navigation already updated before a release wait is not rolled back.
     */
    public suspend fun closeCompletedAgentTabs(): Boolean

    /**
     * Closes all currently open child handles without stopping backend work or
     * deleting persisted Session data.
     *
     * Returns false without mutating navigation when no tabs are open. Popups owned
     * by any removed tab, including Login's retained Settings or an Agent-bound
     * directory popup, are closed in the same serialized command; global popups
     * without a tab owner remain open. Selects the existing New Session child and
     * clears return links. Every removed handle is shut down even if an earlier
     * release throws, attaching subsequent failures via [Throwable.addSuppressed].
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if local release fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * navigation already updated before a release wait is not rolled back.
     */
    public suspend fun closeAllTabs(): Boolean

    /** Archives an exact owned root Session; closes its tab only when [closeTab] is true and archiving succeeds. */
    public suspend fun archiveSession(target: AgentTabViewModel, closeTab: Boolean = false): Boolean

    /** Unarchives an exact owned root Session. */
    public suspend fun unarchiveSession(target: AgentTabViewModel): Boolean

    /** Requests continuation of an exact owned subagent without adding a message. */
    public suspend fun resumeAgent(target: AgentTabViewModel): Boolean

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
    public suspend fun submitNewSession(expectedRevision: Long): AgentTabViewModel?

    public val identity: StateFlow<SettingsIdentity>
    public suspend fun openSettings(initialPage: SettingsNavState): ApplicationPopupState.Settings?
    public fun createSessionEditor(target: AgentPageActionTarget): SessionSettingsViewModel

    public fun initializeEnvironmentFiles(): Unit = Unit
    public suspend fun openWorkingDirectory(target: WorkingDirectoryTarget): ApplicationPopupState.WorkingDirectory?
    public suspend fun openRename(
        rootAgentId: AgentId, ownerTab: AgentTabViewModel? = null,
    ): ApplicationPopupState.RenameSession
    public fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean
    public suspend fun openDelete(
        rootAgentId: AgentId, ownerTab: AgentTabViewModel? = null,
    ): ApplicationPopupState.DeleteSession?
    public suspend fun openLogin(
        returnTo: ApplicationPopupState.Settings, target: GlobalSettingsEffect.OpenLogin,
    ): ApplicationPopupState.Login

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
