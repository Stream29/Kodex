package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.NewSessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.SessionSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import kotlinx.coroutines.CoroutineScope

/** Navigation and child disposal only; each supplied child already owns its exact commands. */
public expect fun createSettingsViewModel(
    initialPage: SettingsPage,
    global: GlobalSettingsViewModel,
    session: SessionSettingsViewModel,
    newSession: NewSessionSettingsViewModel,
    access: AccessSettingsViewModel? = null,
    ownerScope: CoroutineScope? = null,
): SettingsViewModel
