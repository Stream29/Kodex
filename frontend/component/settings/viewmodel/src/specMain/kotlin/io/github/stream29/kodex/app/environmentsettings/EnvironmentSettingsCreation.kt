package io.github.stream29.kodex.app.environmentsettings

import kotlinx.coroutines.CoroutineScope

/** Observe shared environment descriptors and execute revocation commands in a child of [ownerScope]. */
public expect fun createEnvironmentSettingsViewModel(
    dependencies: EnvironmentSettingsDependencies,
    ownerScope: CoroutineScope,
): EnvironmentSettingsViewModel
