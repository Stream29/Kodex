package io.github.stream29.kodex.app.modelcatalog

import kotlinx.coroutines.CoroutineScope

/** Creates one short-lived model catalog settings child; page entry remains read-only. */
public expect fun createModelCatalogSettingsViewModel(
    dependencies: ModelCatalogSettingsDependencies,
    ownerScope: CoroutineScope,
): ModelCatalogSettingsViewModel
