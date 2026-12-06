package io.github.stream29.kodex.cli.sessiontabbar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import com.jakewharton.mosaic.ui.unit.IntOffset
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarRenderer
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuPlacement
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import io.github.stream29.kodex.cli.components.TuiPopupAnchor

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
    builtIn: ApplicationTabBarProjection,
    columns: Int,
    onOperationFailure: (Throwable) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
    onOpenAcpTabMenu: (AcpSessionTabViewModel, MosaicSessionTabMenuPlacement) -> Unit,
): Unit
