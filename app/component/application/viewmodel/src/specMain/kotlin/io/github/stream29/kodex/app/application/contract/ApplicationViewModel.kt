package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import kotlinx.coroutines.flow.StateFlow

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
 * It owns ordered Agent and ACP tabs, selection, the current exclusive popup child,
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
    /** Stable, lazy grouped catalog; independent of selected Agents and exclusive popups. */
    public val sessionCatalog: SessionGroupsViewModel? get() = null
    /** Stable ACP catalog when the host supplies ACP access. */
    public val acpCatalog: AcpCatalogViewModel? get() = null
    /** Lazily owned global schedules catalog when the host supplies a schedules port. */
    public val schedulesCatalog: SchedulesCatalogViewModel? get() = null
    /** Stable ACP creation draft, separate from both persisted tabs and [newSession]. */
    public val newAcpSession: NewAcpSessionViewModel? get() = null
    /** The exclusive overlay; children are borrowed by its renderer. */
    public val popup: StateFlow<ApplicationPopupState>

    /**
     * Opens or reuses one Session child, unarchives it, and selects its tab.
     * @throws IllegalStateException if the Application is closed or the registry
     * violates stable-handle reuse.
     * @throws Exception if opening/unarchiving fails; navigation remains unchanged.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     */
    public suspend fun openSession(rootAgentId: AgentId): PersistedSessionViewModel

    /** Opens or reuses an exact Agent, with no Session archive/unarchive side effect. */
    public suspend fun openAgent(agentId: AgentId): AgentTabViewModel

    /** Opens or selects the ACP session by ID without attaching it. Returns null without ACP access. */
    public suspend fun openAcpSession(sessionId: AcpSessionId): AcpSessionTabViewModel? = null

    /** Selects the ACP draft without spawning a session. Does nothing without ACP access. */
    public suspend fun openNewAcpSession(): Unit = Unit

    /** Browses the selected ACP daemon without changing the built-in draft. */
    public suspend fun openNewAcpWorkingDirectoryPopup(): ApplicationPopupState.WorkingDirectory? = null

    /** Selects the exact open child, never a replacement with the same ID. */
    public suspend fun selectAcpTab(target: AcpSessionTabViewModel): Boolean = false

    /** Closes the currently open ACP tab for this ID. Does not stop or delete the session. */
    public suspend fun closeAcpTab(sessionId: AcpSessionId): Boolean = false

    /** Closes an exact captured tab for renderer callbacks that may outlive that tab. */
    public suspend fun closeAcpTab(target: AcpSessionTabViewModel): Boolean = false

    /** Archives before closing the exact tab. A stale or loading handle is not written. */
    public suspend fun closeAndArchiveAcpSession(target: AcpSessionTabViewModel): Boolean = false

    /** Updates the exact tab and catalog without closing the tab. */
    public suspend fun unarchiveAcpSession(target: AcpSessionTabViewModel): Boolean = false

    /** Captures the exact loaded tab; closing that tab invalidates the confirmation. */
    public suspend fun openRenameAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.RenameSession? = null

    /** Captures the exact loaded non-running tab and rechecks it at confirmation. */
    public suspend fun openDeleteAcpSessionPopup(target: AcpSessionTabViewModel): ApplicationPopupState.DeleteAcpSession? = null

    /** Validates the exact creation row both before and after opening its child. */
    public suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
    ): Unit

    /** Selects the direct parent without closing the child, then attempts the requested anchor. */
    public suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor): Unit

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
    public suspend fun selectNewSession(): Unit

    /** Selects the existing draft and changes only its own working directory. */
    public suspend fun selectNewSessionInDirectory(cwd: String): Unit

    /** Selects the existing draft and changes its bound environment and working directory. */
    public suspend fun selectNewSessionInDirectory(cwd: String, environmentId: String): Unit =
        selectNewSessionInDirectory(cwd)

    /** Selects the existing draft and changes its bound environment, resolving its default directory. */
    public suspend fun selectNewSessionInEnvironment(environmentId: String): Unit =
        selectNewSession()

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
     * Archives one exact persisted child and closes its tab after Archive succeeds.
     * Returns false when [target] is no longer owned; Archive is not Stop or Delete.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if archive or local release fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled.
     */
    public suspend fun closeAndArchiveSession(target: PersistedSessionViewModel): Boolean

    /**
     * Submits the singleton's exact composer revision, then appends/selects the result.
     * Zero-length, stale and in-progress duplicate events return null without effects.
     * Admission rejects duplicates before waiting for the application command mutex;
     * revision is checked again at the mutation boundary.
     *
     * Accepted creation, append, resume admission, reset and navigation belong to
     * the surviving frontend command owner, not the renderer's waiting coroutine.
     * Cancelling that wait does not cancel accepted work. A live waiter receives the
     * original failure; an abandoned wait routes failures through the owner's existing
     * CoroutineExceptionHandler (the host's reportUnhandledError outlet), never both.
     * The singleton is not closed. Failure does not publish partial results, recover,
     * retry, delete the created entity or navigate.
     *
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if creation, storage, opening, or
     * transport fails; the actual failure escapes without catch-all conversion.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * backend work already accepted is not cancelled or automatically retried.
     */
    public suspend fun submitNewSession(expectedRevision: Long): PersistedSessionViewModel?

    /**
     * Opens Settings for the exact currently-owned [target], or no Session for null.
     * @throws IllegalArgumentException if target is no longer owned.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openSettingsPopup(
        target: PersistedSessionViewModel?,
        initialPage: SettingsPage,
    ): ApplicationPopupState.Settings

    /** Opens settings for the bound Agent; returns null if its page is no longer selected. */
    public suspend fun openAgentSettingsPopup(target: AgentPageActionTarget): ApplicationPopupState.Settings? = null

    /** Opens a working-directory picker whose eventual selection still requires the captured Agent page. */
    public suspend fun openAgentWorkingDirectoryPopup(target: AgentPageActionTarget): ApplicationPopupState.WorkingDirectory? = null

    /**
     * Opens a Rename child for the exact currently-owned [target].
     * @throws IllegalArgumentException if target is no longer owned.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openRenameSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.RenameSession

    /**
     * Opens a Delete child for the captured persisted index, even without an open tab.
     * @throws IllegalStateException if the Application is closed.
     * @throws Exception if child creation fails, preserving the current popup.
     * @throws kotlinx.coroutines.CancellationException if cancelled during admission.
     */
    public suspend fun openDeleteSessionPopup(
        rootAgentId: AgentId,
    ): ApplicationPopupState.DeleteSession

    /** Opens Delete only for the captured root tab, not for a same-index replacement. */
    public suspend fun openDeleteSessionPopup(target: PersistedSessionViewModel): ApplicationPopupState.DeleteSession?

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
        target: AgentSettingsViewModel,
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
