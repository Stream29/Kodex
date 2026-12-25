package io.github.stream29.kodex.app.providerssettings

import kotlinx.coroutines.CoroutineScope

/** Creates a [ProvidersSettingsViewModel] observing borrowed [dataSource] streams under [ownerScope]. */
public expect fun createProvidersSettingsViewModel(
    dataSource: ProvidersSettingsDataSource,
    ownerScope: CoroutineScope,
): ProvidersSettingsViewModel
