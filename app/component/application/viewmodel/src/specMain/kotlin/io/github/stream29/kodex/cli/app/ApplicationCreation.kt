package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesPort
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Creates the navigation/popup owner using the same typed ports as the CLI host.
 * The caller owns [ownerScope] and must close and shut down the returned owner.
 * Its CoroutineExceptionHandler is the existing unhandled-error outlet for an
 * accepted submission whose renderer waiter has gone away.
 * No renderer, RPC transport or backend lifetime is created here.
 * [turnErrors] borrows the live, non-replaying error feed for an exact tab.
 * The binding owns the five subscriptions and follows binding replacement;
 * this observer never opens an additional transport subscription.
 * Pass the frontend's existing [toastHost] to share notifications with the host.
 */
public expect fun createApplicationViewModel(
    sessions: PersistedSessionViewModelRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    sessionGroups: ApplicationSessionCatalog? = null,
    schedules: SchedulesCatalogPort? = null,
    subagents: SubagentsCatalogPort? = null,
    turnErrors: (AgentTabViewModel) -> Flow<TurnError> = { emptyFlow() },
    toastHost: FrontendToastHost? = null,
    workspaceFilesPort: WorkspaceFilesPort? = null,
): ApplicationViewModel

/**
 * Multi-environment overload passing `(initialDirectory, environmentId)` when opening a directory picker.
 */
public expect fun createApplicationViewModel(
    sessions: PersistedSessionViewModelRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (initialDirectory: String, environmentId: String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    sessionGroups: ApplicationSessionCatalog? = null,
    schedules: SchedulesCatalogPort? = null,
    subagents: SubagentsCatalogPort? = null,
    turnErrors: (AgentTabViewModel) -> Flow<TurnError> = { emptyFlow() },
    toastHost: FrontendToastHost? = null,
    workspaceFilesPort: WorkspaceFilesPort? = null,
): ApplicationViewModel
