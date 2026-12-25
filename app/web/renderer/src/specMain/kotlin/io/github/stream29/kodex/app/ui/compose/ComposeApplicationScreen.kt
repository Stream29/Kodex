package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SidebarSettingsViewModel
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SettingsHostCapabilities
import kotlinx.coroutines.flow.StateFlow

/** Opens an external URL with the browser launcher or throws its credential-free diagnostic. */
public expect suspend fun openBrowserExternalUrl(url: String): Boolean

/** Host-owned browser session display; a null [signOut] means authentication is host-managed. */
public data class BrowserSessionDisplay(
    val label: String?,
    val signOut: BrowserSignOutAction?,
)

public data class BrowserSignOutAction(
    val pending: Boolean,
    val failure: String?,
    val request: () -> Unit,
    val confirmationMessage: String? = null,
    val confirm: (() -> Unit)? = null,
    val dismissConfirmation: (() -> Unit)? = null,
)

/**
 * Graphical root over the shared application composition. Mount inside UiTheme and a finite
 * Compose UI surface. Borrows all owners; unmount does not shut down the Application/backend.
 * Authentication, RPC connection ownership and URL launching remain the browser host's concern.
 * Existing width preferences are logical columns measured with this renderer's current '0' advance,
 * not terminal cells or raw pixels. Dragging converts back before updating the same width owner.
 */
@Composable
public expect fun ComposeApplicationScreen(
    viewModel: ApplicationViewModel,
    newLineKey: StateFlow<NewLineKey>,
    sidebarSettings: SidebarSettingsViewModel,
    onOperationFailure: (Throwable) -> Unit,
    openExternalUrl: suspend (String) -> Boolean,
    capabilities: SettingsHostCapabilities = SettingsHostCapabilities(),
    browserSession: BrowserSessionDisplay? = null,
): Unit
