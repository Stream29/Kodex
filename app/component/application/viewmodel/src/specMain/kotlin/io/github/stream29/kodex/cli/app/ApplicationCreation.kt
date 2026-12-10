package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import kotlinx.coroutines.CoroutineScope

/**
 * Creates the navigation/popup owner using the same typed ports as the CLI host.
 * The caller owns [ownerScope] and must close and shut down the returned owner.
 * Its CoroutineExceptionHandler is the existing unhandled-error outlet for an
 * accepted submission whose renderer waiter has gone away.
 * No renderer, RPC transport or backend lifetime is created here.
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
): ApplicationViewModel
