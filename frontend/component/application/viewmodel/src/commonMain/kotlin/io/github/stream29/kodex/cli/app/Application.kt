@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.flow.StateFlow

public actual class KodexApplication actual constructor(
    public actual val viewModel: ApplicationViewModel,
    public actual val newLineKey: StateFlow<NewLineKey>,
    public actual val sidebarSettings: SidebarSettingsViewModel,
    public actual val reportUnhandledError: (Throwable) -> Unit,
    public actual val authenticationExpired: StateFlow<String?>,
    public actual val toastHost: FrontendToastHost,
) {
    public actual val toasts: StateFlow<List<FrontendToast>> get() = toastHost.toasts
    public actual fun dismissToast(id: Long): Unit = toastHost.dismissToast(id)
}
