package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesRootKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogManualFolds
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummaryStore
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogManualFolds
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentReads
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesPort
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.schedules.SchedulesCatalogManualFolds
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Optional host-local workspace continuity seeds preloaded before constructing the application
 * ViewModels so initial catalog queries (notably `CatalogReadQuery.View`) include restored manual
 * fold overrides on their first RPC without duplicate fetches.
 */
public data class WorkspaceLocalSeed(
    public val sessionCatalogFolds: SessionCatalogManualFolds? = null,
    public val tasksCatalogFolds: TasksCatalogManualFolds? = null,
    public val schedulesCatalogFolds: SchedulesCatalogManualFolds? = null,
    public val recentDirectories: Map<String, List<String>>? = null,
    public val environmentFileFolds: Map<EnvironmentFilesRootKey, List<String>>? = null,
)

/**
 * Creates the navigation/popup owner using the same typed ports as the CLI host.
 * The caller owns [ownerScope] and must close and shut down the returned owner.
 * Its CoroutineExceptionHandler is the existing unhandled-error outlet for an
 * accepted submission whose renderer waiter has gone away.
 * No renderer, RPC transport or backend lifetime is created here.
 * [turnErrors] borrows the live, non-replaying error feed for all Agents.
 * The binding owns the five subscriptions and follows binding replacement;
 * this observer never opens an additional transport subscription.
 * Pass the frontend's existing [toastHost] to share notifications with the host.
 */
public expect fun createApplicationViewModel(
    sessions: AgentTabRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (initialDirectory: String, environmentId: String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    summaryStore: AgentSummaryStore,
    sessionGroups: SessionGroupReads? = null,
    schedules: SchedulesCatalogPort? = null,
    subagents: SubagentReads? = null,
    turnErrors: Flow<AgentTurnError> = emptyFlow(),
    toastHost: FrontendToastHost? = null,
    environmentFilesPort: EnvironmentFilesPort? = null,
    recentDirectories: RecentDirectoriesRegistry? = null,
    initialWorkspaceSeed: WorkspaceLocalSeed? = null,
): ApplicationViewModel
