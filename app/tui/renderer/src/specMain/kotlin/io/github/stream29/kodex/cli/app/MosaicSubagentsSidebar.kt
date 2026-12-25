package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.ui.BoxScope
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.SubagentsSidebarViewModel

public interface MosaicSubagentsRenderer : SubagentsSidebarRenderer {
    /** Mount once at the popup host, outside the scrolling sidebar. */
    @Composable
    public fun Overlays()
}

@Composable
public expect fun BoxScope.rememberMosaicSubagentsRenderer(
    columns: Int,
    onOpenInteractiveOverlay: () -> Unit,
): MosaicSubagentsRenderer

@Composable
public expect fun MosaicSubagentsSidebar(
    viewModel: SubagentsSidebarViewModel?,
    columns: Int,
    renderer: MosaicSubagentsRenderer,
    onCollapse: () -> Unit,
    reportFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)? = null,
): Unit
