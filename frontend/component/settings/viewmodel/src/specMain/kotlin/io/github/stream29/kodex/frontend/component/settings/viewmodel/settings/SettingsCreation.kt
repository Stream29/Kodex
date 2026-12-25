package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.SettingsNavState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Navigation and child disposal only; each supplied child already owns its exact commands. */
public expect fun createSettingsViewModel(
    initialPage: SettingsNavState,
    identity: StateFlow<SettingsIdentity>,
    global: GlobalSettingsViewModel,
    governance: GovernanceViewModel,
    shared: SharedPreferencesViewModel,
    access: AccessSettingsViewModel,
    ownerScope: CoroutineScope,
): SettingsViewModel
