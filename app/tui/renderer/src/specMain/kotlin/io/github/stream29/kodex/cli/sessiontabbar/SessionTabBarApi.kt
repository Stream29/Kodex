package io.github.stream29.kodex.cli.sessiontabbar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarRenderer
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.tui.components.TuiDropdownState
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import io.github.stream29.kodex.app.tui.components.TuiPopupAnchor

public data class MosaicSessionTabMenuPlacement(
    public val anchor: TuiPopupAnchor,
    public val clickPosition: IntOffset?,
) : SessionTabMenuPlacement

@Composable
public expect fun rememberMosaicSessionTabBarRenderer(
    columns: Int,
    runningIndicatorFrame: State<String>,
): SessionTabBarRenderer

/** Renders the mixed navigation snapshot in order. Menu callbacks borrow exact, open children. */
@Composable
public expect fun MosaicApplicationTabBar(
    viewModel: ApplicationViewModel,
    navigation: ApplicationNavigationState,
    tabs: ApplicationTabBarProjection,
    columns: Int,
    identity: SettingsIdentity,
    accountMenu: TuiDropdownState,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
): Unit

@Composable
public expect fun BoxScope.MosaicAccountMenu(
    identity: SettingsIdentity,
    dropdown: TuiDropdownState,
    onOpenSettings: (SettingsScope) -> Unit,
): Unit
