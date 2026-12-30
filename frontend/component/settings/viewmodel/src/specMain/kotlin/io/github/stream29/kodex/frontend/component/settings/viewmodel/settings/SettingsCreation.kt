package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * The window owns navigation, Profile visits and child disposal.
 * @param readProfileRole Optional check for the caller at entry. Returns the caller accepted by
 * the workspace after publishing the latest role. Null disables the check.
 */
public expect fun createSettingsViewModel(
    initialPage: SettingsNavState,
    identity: StateFlow<SettingsIdentity>,
    global: GlobalSettingsViewModel,
    governance: GovernanceViewModel,
    shared: SharedPreferencesViewModel,
    access: AccessSettingsViewModel,
    ownerScope: CoroutineScope,
    readProfileRole: (suspend (UserContext) -> UserContext)? = null,
): SettingsViewModel
