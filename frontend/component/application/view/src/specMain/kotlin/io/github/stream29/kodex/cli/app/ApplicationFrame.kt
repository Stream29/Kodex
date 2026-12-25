package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel

import io.github.stream29.kodex.frontend.component.widgets.ui.AgentSummaryReader
import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.frontend.component.history.view.HistorySubagentNavigation
import io.github.stream29.kodex.frontend.component.historyindex.view.historyindex.HistoryIndexNavigation

/** Read-only observations frozen for one root composition; no registry, execution or writable state. */
public interface ApplicationFrame {
    public val navigation: ApplicationNavigationState
    public val popup: ApplicationPopupState
    public val tabs: ApplicationTabBarProjection
    public val selectedAgent: AgentViewModel?
    public val selectedLifecycle: PersistedSessionLifecycleState?
}

/** One read-only Compose bridge per mounted application. */
@Composable
public expect fun rememberApplicationSummaries(viewModel: ApplicationViewModel): AgentSummaryReader

/** Observes each tab's Agent once and keys selected lifecycle observation by exact child. */
@Composable
public expect fun collectApplicationFrame(viewModel: ApplicationViewModel): ApplicationFrame

/** Focus by typed root Agent identity, with a group key when the current workspace is known. */
@Composable
public expect fun collectSessionGroupFocus(viewModel: ApplicationViewModel, frame: ApplicationFrame): SessionGroupFocus?

/** Borrowed Agent surface or the existing loading/failure/closed message; never creates a Session. */
@Composable
public expect fun ApplicationPersistedSurfaceContent(
    frame: ApplicationFrame,
    agent: @Composable (AgentViewModel) -> Unit,
    status: @Composable (String) -> Unit,
): Unit

/** Renders the exact selected tab's status, with an action only for a retryable failure. */
@Composable
public expect fun ApplicationPersistedSurfaceContent(
    frame: ApplicationFrame,
    agent: @Composable (AgentViewModel) -> Unit,
    status: @Composable (detail: String, onRetry: (() -> Unit)?) -> Unit,
): Unit

/** Captured root targets; callers never replace them with the selected tab after suspension. */
public interface ApplicationRootActions {
    public fun openNewSession()
    public fun browseWorkingDirectory(): Unit
    public fun openSharedSettings(): Unit
    public fun openAccountSettings(scope: SettingsScope): Unit
    public fun browseAgentWorkingDirectory(target: AgentPageActionTarget): Unit
}

@Composable
public expect fun rememberSessionEditor(viewModel: ApplicationViewModel, target: AgentPageActionTarget): SessionSettingsViewModel?

/** Captures the page's existing selection without choosing or opening any Agent. */
@Composable
public expect fun rememberAgentPageActionTarget(tab: AgentTabViewModel, agent: AgentViewModel): AgentPageActionTarget

/** Connects the existing Index actions to an exact Agent in one captured tab. */
@Composable
public expect fun rememberApplicationIndexNavigation(
    viewModel: ApplicationViewModel, frame: ApplicationFrame, onOperationFailure: (Throwable) -> Unit,
): HistoryIndexNavigation?

/** Connects main-history subagent Enter directly to an exact Agent's History, decoupled from History Index. */
@Composable
public expect fun rememberApplicationHistorySubagentNavigation(
    viewModel: ApplicationViewModel, frame: ApplicationFrame, onOperationFailure: (Throwable) -> Unit,
): HistorySubagentNavigation?

/** Waits belong to the root mount. Ordinary failures use its existing outlet; no cancellation report or retry. */
@Composable
public expect fun rememberApplicationRootActions(
    viewModel: ApplicationViewModel, onOperationFailure: (Throwable) -> Unit,
): ApplicationRootActions
