@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToast
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FrontendToastHost
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import kotlinx.coroutines.flow.StateFlow

/** Only local frontend presentation is passed to the renderer. */
public expect class KodexApplication(
    viewModel: ApplicationViewModel,
    newLineKey: StateFlow<NewLineKey>,
    sidebarSettings: SidebarSettingsViewModel,
    reportUnhandledError: (Throwable) -> Unit,
    authenticationExpired: StateFlow<String?>,
    toastHost: FrontendToastHost,
) {
    public val viewModel: ApplicationViewModel
    public val newLineKey: StateFlow<NewLineKey>
    public val sidebarSettings: SidebarSettingsViewModel
    /**
     * The actual frontend host outlet for unhandled non-cancellation operations.
     * Logs the original failure, shows a toast, and offers an observation for backend Hook admission.
     * Return is not admission or execution completion.
     * Delivery is live and best-effort, with no replay and 64 buffered messages;
     * a slow consumer drops the oldest buffered observation.
     * Cancellation is not reported. No backend Agent Stop is fabricated. Closing the
     * Application cancels unsent local observations, not work already admitted by the backend.
     */
    public val reportUnhandledError: (Throwable) -> Unit
    /** The first validated auth rejection for this workspace, retained until it is closed. */
    public val authenticationExpired: StateFlow<String?>
    public val toastHost: FrontendToastHost
    public val toasts: StateFlow<List<FrontendToast>>
    public fun dismissToast(id: Long)
}
